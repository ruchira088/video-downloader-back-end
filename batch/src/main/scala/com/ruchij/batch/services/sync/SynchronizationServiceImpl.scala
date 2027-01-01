package com.ruchij.batch.services.sync

import cats.data.OptionT
import cats.effect.implicits.*
import cats.effect.{Async, Sync}
import cats.implicits.*
import cats.{Applicative, ApplicativeError, Functor, MonadThrow, ~>}
import com.ruchij.batch.daos.filesync.FileSyncDao
import com.ruchij.batch.daos.filesync.models.FileSync
import com.ruchij.batch.services.enrichment.VideoEnrichmentService
import com.ruchij.batch.services.sync.SynchronizationServiceImpl.*
import com.ruchij.batch.services.sync.models.FileSyncResult.*
import com.ruchij.batch.services.sync.models.{FileSyncResult, SynchronizationResult}
import com.ruchij.batch.services.video.BatchVideoService
import com.ruchij.batch.utils.Constants
import com.ruchij.core.config.StorageConfiguration
import com.ruchij.core.daos.resource.FileResourceDao
import com.ruchij.core.daos.resource.models.FileResource
import com.ruchij.core.daos.scheduling.SchedulingDao
import com.ruchij.core.daos.scheduling.models.{RangeValue, ScheduledVideoDownload, SchedulingStatus}
import com.ruchij.core.daos.snapshot.SnapshotDao
import com.ruchij.core.daos.video.VideoDao
import com.ruchij.core.daos.video.models.Video
import com.ruchij.core.daos.videometadata.VideoMetadataDao
import com.ruchij.core.daos.videometadata.models.{VideoMetadata, VideoSite}
import com.ruchij.core.daos.workers.models.VideoScan
import com.ruchij.core.daos.workers.models.VideoScan.ScanStatus
import com.ruchij.core.daos.workers.models.VideoScan.ScanStatus.{Idle, InProgress}
import com.ruchij.core.exceptions.ResourceNotFoundException
import com.ruchij.core.logging.Logger
import com.ruchij.core.services.config.ConfigurationService
import com.ruchij.core.services.config.models.SharedConfigKey
import com.ruchij.core.services.config.models.SharedConfigKey.VideoScanningStatus
import com.ruchij.core.services.hashing.HashingService
import com.ruchij.core.services.models.Order.Descending
import com.ruchij.core.services.models.SortBy.Date
import com.ruchij.core.services.repository.FileRepositoryService.FileRepository
import com.ruchij.core.services.repository.FileTypeDetector
import com.ruchij.core.services.video.VideoAnalysisService
import com.ruchij.core.types.FunctionKTypes.{given, *}
import com.ruchij.core.types.Clock
import fs2.Stream
import org.http4s.{MediaType, Uri}

import java.util.Locale
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.matching.Regex

class SynchronizationServiceImpl[F[_]: Async: Clock, A, T[_]: MonadThrow](
  fileRepositoryService: FileRepository[F, A],
  fileResourceDao: FileResourceDao[T],
  videoMetadataDao: VideoMetadataDao[T],
  schedulingDao: SchedulingDao[T],
  fileSyncDao: FileSyncDao[T],
  videoDao: VideoDao[T],
  snapshotDao: SnapshotDao[T],
  batchVideoService: BatchVideoService[F],
  videoEnrichmentService: VideoEnrichmentService[F],
  hashingService: HashingService[F],
  videoAnalysisService: VideoAnalysisService[F],
  sharedConfigurationService: ConfigurationService[F, SharedConfigKey],
  fileTypeDetector: FileTypeDetector[F, A],
  storageConfiguration: StorageConfiguration
)(using transaction: T ~> F)
    extends SynchronizationService[F] {

  private val logger = Logger[SynchronizationServiceImpl[F, A, T]]

  private val scanFileRepositoryForUnaccountedVideos: F[SynchronizationResult] =
    Stream
      .emits[F, String](storageConfiguration.videoFolder :: storageConfiguration.otherVideoFolders)
      .evalTap { path =>
        logger.info[F](s"Scanning $path...")
      }
      .flatMap(fileRepositoryService.list)
      .mapAsyncUnordered(MaxConcurrentSyncCount) { filePath =>
        isFileSupported(filePath)
          .flatMap { isVideoFilePath =>
            if (isVideoFilePath) syncVideo(filePath)
            else
              logger
                .trace[F](s"Ignoring $filePath")
                .productR(Applicative[F].pure[FileSyncResult](IgnoredFile(filePath)))
          }
      }
      .evalTap {
        case VideoSynced(video) =>
          logger.info[F](s"Sync completed for ${video.fileResource.path}")

        case _ => Applicative[F].unit
      }
      .fold(SynchronizationResult.Zero)(_ + _)
      .compile
      .lastOrError

  /** A video folder that is missing or unreadable is most likely an unmounted volume. Every video in it would then look
    * like it has lost its file, so the deletion pass only runs when all the configured folders are usable. An empty
    * folder, without a file at any depth, is just as suspicious if the database has videos stored in it, but is fine
    * otherwise, as nothing may have been stored in it yet.
    */
  private val unavailableVideoFolders: F[List[(String, String)]] =
    (storageConfiguration.videoFolder :: storageConfiguration.otherVideoFolders).flatTraverse { folder =>
      fileRepositoryService
        .exists(folder)
        .flatMap { exists =>
          if (!exists) Applicative[F].pure[Option[String]](Some("does not exist"))
          else
            containsFile(folder).flatMap { hasFile =>
              if (hasFile) Applicative[F].pure[Option[String]](None)
              else
                hasVideosStoredIn(folder).map { hasVideos =>
                  if (hasVideos) Some("is empty, but has videos stored in it") else None
                }
            }
        }
        .handleError(throwable => Some(s"cannot be read: ${throwable.getMessage}"))
        .map(_.map(reason => folder -> reason).toList)
    }

  // The listing is recursive, and includes the directories, which are told apart from the files by reading them
  private def containsFile(folder: String): F[Boolean] =
    fileRepositoryService
      .list(folder)
      .filter(path => stripTrailingDelimiter(path) != stripTrailingDelimiter(folder))
      .evalFilter(isReadableFile)
      .take(1)
      .compile
      .last
      .map(_.nonEmpty)

  private def isReadableFile(path: String): F[Boolean] =
    fileRepositoryService
      .read(path, Some(0), Some(1))
      .flatMap(_.fold(Applicative[F].pure(false))(_.compile.drain.as(true)))
      .handleError(_ => false)

  private def hasVideosStoredIn(folder: String): F[Boolean] = {
    val folderPath = stripTrailingDelimiter(folder)

    getAllVideos(0, 50)
      .exists { video =>
        video.fileResource.path.startsWith(folderPath + "/") || video.fileResource.path.startsWith(folderPath + "\\")
      }
      .compile
      .last
      .map(_.getOrElse(false))
  }

  private def scanForMissingVideoFiles(scanCount: Int = 0): F[SynchronizationResult] =
    unavailableVideoFolders.flatMap {
      case Nil => deleteVideosWithMissingFiles(scanCount)

      case unavailableFolders =>
        logger
          .warn[F] {
            "Skipping the deletion of videos with missing video files, because the video folders are not available: " +
              unavailableFolders.map { case (folder, reason) => s"$folder $reason" }.mkString(", ")
          }
          .as(SynchronizationResult.Zero)
    }

  private def deleteVideosWithMissingFiles(scanCount: Int): F[SynchronizationResult] =
    logger
      .info[F](s"Searching for videos with missing video files. scanCount=$scanCount")
      .productR {
        getAllVideos(0, 50)
          .evalFilterNot { video =>
            fileRepositoryService.exists(video.fileResource.path)
          }
          .evalMap { video =>
            logger
              .warn[F](
                f"Deleting video id=${video.videoMetadata.id}, size=${video.fileResource.size} url=${video.videoMetadata.url}, path=${video.fileResource.path}"
              )
              .productR(batchVideoService.deleteById(video.videoMetadata.id, deleteVideoFile = false))
              .productR {
                logger.warn[F](f"Deleted video id=${video.videoMetadata.id}")
              }
              .as[FileSyncResult](MissingVideoFile(video))
              .recoverWith {
                errorHandler[F, Unit](video.fileResource.path) { throwable =>
                  logger.error[F](s"Unable to delete video id=${video.videoMetadata.id}", throwable)
                }.andThen(_.map(identity[FileSyncResult]))
              }
          }
          .fold(SynchronizationResult.Zero)(_ + _)
          .compile
          .lastOrError
          .flatMap { result =>
            // Deleting rows shifts the pages, so scan again until a pass deletes nothing. Videos that failed to delete
            // are reported again by the next pass, so only the errors of the last pass are kept.
            if (result.missingVideoFiles == 0) Applicative[F].pure(result)
            else deleteVideosWithMissingFiles(scanCount + 1).map(_ + result.copy(syncErrors = 0))
          }
      }

  /** An image folder that is missing, unreadable or empty is most likely an unmounted volume. Every snapshot would then
    * look like it has lost its file, and retaking them all would orphan the files on the volume.
    */
  private val isImageFolderAvailable: F[Boolean] =
    fileRepositoryService
      .exists(storageConfiguration.imageFolder)
      .flatMap(exists => if (exists) containsFile(storageConfiguration.imageFolder) else Applicative[F].pure(false))
      .handleError(_ => false)

  private val scanForVideoWithoutSnapshots: F[SynchronizationResult] =
    logger
      .info[F](s"Scanning for videos without ${VideoEnrichmentService.SnapshotCount} snapshots")
      .productR(isImageFolderAvailable)
      .flatTap { imageFolderAvailable =>
        if (imageFolderAvailable) Applicative[F].unit
        else
          logger.warn[F](
            s"Not checking for missing snapshot files, because ${storageConfiguration.imageFolder} is missing or empty"
          )
      }
      .flatMap { imageFolderAvailable =>
        getAllVideos(0, 50)
          .evalMap { video =>
            // A video that fails is logged and skipped, so that it cannot abort the scan for the videos after it
            transaction { snapshotDao.findByVideo(video.videoMetadata.id, None) }
              .flatMap { snapshots =>
                if (snapshots.size != VideoEnrichmentService.SnapshotCount) Applicative[F].pure(false)
                else if (imageFolderAvailable)
                  snapshots.toList.forallM(snapshot => fileRepositoryService.exists(snapshot.fileResource.path))
                else Applicative[F].pure(true)
              }
              .flatMap { hasAllSnapshots =>
                if (hasAllSnapshots) Applicative[F].pure(Option.empty[FileSyncResult])
                else
                  videoEnrichmentService
                    .videoSnapshots(video)
                    .as(Option[FileSyncResult](VideoSnapshotsCreated(video)))
              }
              .recoverWith {
                errorHandler[F, Unit](video.fileResource.path) { throwable =>
                  logger.error[F](s"Unable to create snapshots for video id=${video.videoMetadata.id}", throwable)
                }.andThen(_.map(syncError => Option[FileSyncResult](syncError)))
              }
          }
          .unNone
          .fold(SynchronizationResult.Zero)(_ + _)
          .compile
          .lastOrError
      }

  private def setVideoScanningStatus(scanStatus: ScanStatus): F[Option[VideoScan]] =
    Clock[F].timestamp.flatMap { timestamp =>
      sharedConfigurationService.put(VideoScanningStatus, VideoScan(timestamp, scanStatus))
    }

  /** The status expires, so that a worker that dies during a scan does not block new scans forever. A long scan has to
    * keep refreshing it, as it would otherwise look idle, and a second scan could be started alongside it.
    */
  private def refreshVideoScanningStatus: F[Unit] =
    Stream
      .fixedDelay[F](VideoScanningStatusRefreshInterval)
      .evalMap { _ =>
        setVideoScanningStatus(InProgress).void.handleErrorWith { throwable =>
          logger.error[F]("Unable to refresh the video scanning status", throwable)
        }
      }
      .compile
      .drain

  private def scan: F[SynchronizationResult] =
    logger
      .info[F]("Scanning file system for unaccounted videos")
      .productR(scanFileRepositoryForUnaccountedVideos)
      .productL(logger.info[F]("Scanning for missing video files"))
      .product(scanForMissingVideoFiles())
      .productL(logger.info[F]("Scanning for missing video snapshots"))
      .flatMap { case (resultOne, resultTwo) => scanForVideoWithoutSnapshots.map(_ + resultOne + resultTwo) }

  override val sync: F[SynchronizationResult] =
    logger
      .info[F]("Synchronization started")
      .productL(setVideoScanningStatus(InProgress))
      // The refreshing has stopped by the time the final status is set, so it cannot overwrite it
      .productR(refreshVideoScanningStatus.background.surround(scan))
      .productL(logger.info[F]("Synchronization completed"))
      .productL(setVideoScanningStatus(Idle))
      .flatTap { result =>
        logger.info[F](result.prettyPrint)
      }
      .recoverWith { case throwable =>
        setVideoScanningStatus(ScanStatus.Error)
          .productR(ApplicativeError[F, Throwable].raiseError(throwable))
      }

  private def getAllVideos(pageNumber: Int, pageSize: Int): Stream[F, Video] =
    Stream
      .eval {
        transaction {
          videoDao.search(
            term = None,
            videoUrls = None,
            durationRange = RangeValue.all,
            sizeRange = RangeValue.all,
            pageNumber = pageNumber,
            pageSize = pageSize,
            sortBy = Date,
            order = Descending,
            videoSites = None,
            maybeUserId = None
          )
        }
      }
      .flatMap { videos =>
        Stream.emits(videos) ++
          (if (videos.size < pageSize) Stream.empty else getAllVideos(pageNumber + 1, pageSize))
      }

  private def isFileSupported(filePath: String): F[Boolean] = {
    // Cameras and some operating systems write upper case extensions, such as .MP4
    val lowerCaseFilePath = filePath.toLowerCase(Locale.ROOT)

    if (Constants.VideoFileExtensions.exists(extension => lowerCaseFilePath.endsWith("." + extension))) {
      Sync[F]
        .handleError {
          for {
            path <- fileRepositoryService.backedType(filePath)
            fileType <- fileTypeDetector.detect(path)
            isSupported = MediaType.video.all.contains(fileType)
          } yield isSupported
        } { _ =>
          false
        }
    } else
      Applicative[F].pure(false)
  }

  private def syncVideo(videoPath: String): F[FileSyncResult] =
    Clock[F].timestamp.flatMap { startTimestamp =>
      transaction {
        OptionT(videoDao.findByVideoPath(videoPath).map(_.void))
          .orElse {
            OptionT
              .fromOption[T](videoIdFromVideoFile(videoPath))
              .flatMapF(videoId => schedulingDao.getById(videoId, None).map(_.void))
          }
          .orElse {
            OptionT(fileSyncDao.findByPath(videoPath))
              .flatMap { fileSync =>
                if (
                  fileSync.syncedAt.isDefined || fileSync.lockedAt.isBefore(
                    startTimestamp.minus(java.time.Duration.ofMinutes(1))
                  )
                )
                  OptionT(fileSyncDao.deleteByPath(videoPath)).productR(OptionT.none[T, Unit])
                else OptionT.some[T]((): Unit)
              }
          }
          .value
      }.flatMap {
        case None =>
          transaction {
            fileSyncDao
              .insert(FileSync(startTimestamp, videoPath, None))
              .product {
                OptionT(fileResourceDao.findByPath(videoPath))
                  .semiflatMap(fileResource => fileResourceDao.deleteById(fileResource.id))
                  .getOrElse(0)
              }
              .map { case (insertion, deletion) => insertion + deletion }
          }.flatMap { count =>
            if (count > 0)
              addVideo(videoPath).flatTap {
                case _: VideoSynced =>
                  Clock[F].timestamp.flatMap { finishTimestamp =>
                    transaction(fileSyncDao.complete(videoPath, finishTimestamp))
                  }

                // Only a successful import may be marked as synced. Otherwise a later scan would treat the file as
                // an existing video and never retry it, so the lock is released instead.
                case _ => transaction(fileSyncDao.deleteByPath(videoPath))
              }
            else Applicative[F].pure[FileSyncResult](IgnoredFile(videoPath))
          }.handleErrorWith { throwable =>
            logger.warn[F](throwable.getMessage).as[FileSyncResult](IgnoredFile(videoPath))
          }

        case _ => Applicative[F].pure[FileSyncResult](ExistingVideo(videoPath))
      }
    }

  private def addVideo(videoPath: String): F[FileSyncResult] =
    videoFromPath(videoPath)
      .flatMap { video =>
        saveVideo(video).recoverWith { case throwable =>
          batchVideoService
            .deleteById(video.videoMetadata.id, deleteVideoFile = false)
            .productR(ApplicativeError[F, Throwable].raiseError(throwable))
        }
      }
      .map[FileSyncResult](VideoSynced.apply)
      .recoverWith {
        errorHandler[F, Unit](videoPath) { throwable =>
          logger.error[F](s"Unable to add video file at: $videoPath", throwable)
        }.andThen(_.map(identity[FileSyncResult]))
      }

  private def videoFromPath(videoPath: String): F[Video] =
    for {
      _ <- logger.info[F](s"Sync started for $videoPath")
      duration <- videoAnalysisService.videoDurationFromPath(videoPath)

      size <- OptionT(fileRepositoryService.size(videoPath))
        .getOrElseF {
          ApplicativeError[F, Throwable].raiseError(ResourceNotFoundException(s"File not found at $videoPath"))
        }

      path <- fileRepositoryService.backedType(videoPath)
      mediaType <- fileTypeDetector.detect(path)

      videoId <- hashingService.hash(videoPath).map(hash => s"local-$hash")

      snapshot <- videoEnrichmentService.snapshotFileResource(
        videoPath,
        s"${storageConfiguration.imageFolder}/thumbnail-$videoId.${videoEnrichmentService.snapshotMediaType.subType}",
        FiniteDuration(
          (duration * SynchronizationServiceImpl.VideoThumbnailSnapshotTimestamp).toMillis,
          TimeUnit.MILLISECONDS
        )
      )

      uri <- Uri.fromString(Uri.encode(videoPath)).toType[F, Throwable]

      timestamp <- Clock[F].timestamp

      videoTitle = fileName(videoPath)
      videoMetadata = VideoMetadata(uri, videoId, VideoSite.Local, videoTitle, duration, size, snapshot)
      videoFileResource = FileResource(videoId, timestamp, videoPath, mediaType, size)

    } yield Video(videoMetadata, videoFileResource, timestamp, FiniteDuration(0, TimeUnit.MILLISECONDS))

  private def saveVideo(video: Video): F[Video] =
    Clock[F].timestamp
      .flatMap { timestamp =>
        transaction {
          // A missing file removes the video but leaves its metadata. The regenerated
          // thumbnail uses the same path, so retain its resource ID when restoring it.
          videoMetadataDao
            .findById(video.id)
            .flatMap {
              case Some(existing) =>
                fileResourceDao
                  .update(existing.thumbnail.id, video.videoMetadata.thumbnail.size)
                  .productR(
                    videoMetadataDao
                      .update(video.id, None, Some(video.fileResource.size), Some(video.videoMetadata.duration))
                  )
              case None =>
                fileResourceDao
                  .insert(video.videoMetadata.thumbnail)
                  .productR(videoMetadataDao.insert(video.videoMetadata))
            }
            .productR {
              schedulingDao.insert {
                ScheduledVideoDownload(
                  timestamp,
                  timestamp,
                  SchedulingStatus.Completed,
                  video.videoMetadata.size,
                  video.videoMetadata,
                  Some(timestamp),
                  None
                )
              }
            }
            .productR(fileResourceDao.insert(video.fileResource))
        }
      }
      .productR(batchVideoService.insert(video.videoMetadata.id, video.fileResource.id))
      .flatTap(video => videoEnrichmentService.videoSnapshots(video).attempt)
}

object SynchronizationServiceImpl {
  private val VideoThumbnailSnapshotTimestamp = 0.1
  private val PathDelimiter = "[/\\\\]"
  private val MaxConcurrentSyncCount = 8
  // Well within the expiry of SharedConfigKey.VideoScanningStatus
  private val VideoScanningStatusRefreshInterval = 5.minutes
  private val VideoFileVideoIdPattern: Regex = "^([^-]+)-([^-\\.]+).*".r

  private def errorHandler[F[_]: Functor, A](
    videoPath: String
  )(handler: PartialFunction[Throwable, F[A]]): PartialFunction[Throwable, F[SyncError]] = { case throwable =>
    handler(throwable).as(SyncError(throwable, videoPath))
  }

  private def stripTrailingDelimiter(path: String): String =
    path.replaceAll(s"$PathDelimiter+$$", "")

  private def fileName(path: String): String =
    path.split(PathDelimiter).lastOption.getOrElse(path)

  def videoIdFromVideoFile(videoFilePath: String): Option[String] =
    fileName(videoFilePath) match {
      case VideoFileVideoIdPattern(site, videoHash) => Some(s"$site-$videoHash")
      case _ => None
    }

}
