package com.ruchij.batch.services.enrichment

import cats.effect.{Ref, Sync}
import cats.effect.implicits.*
import cats.implicits.*
import cats.{Monad, ~>}
import com.ruchij.batch.services.snapshots.VideoSnapshotService
import com.ruchij.core.config.StorageConfiguration
import com.ruchij.core.daos.resource.FileResourceDao
import com.ruchij.core.daos.resource.models.FileResource
import com.ruchij.core.daos.snapshot.SnapshotDao
import com.ruchij.core.daos.snapshot.models.Snapshot
import com.ruchij.core.daos.video.models.Video
import com.ruchij.core.logging.Logger
import com.ruchij.core.services.repository.RepositoryService
import com.ruchij.core.types.RandomGenerator
import org.http4s.MediaType

import java.util.UUID
import scala.concurrent.duration.FiniteDuration

class VideoEnrichmentServiceImpl[F[_]: Sync: RandomGenerator.Of[UUID], T[_]: Monad](
  videoSnapshotService: VideoSnapshotService[F],
  repositoryService: RepositoryService[F],
  snapshotDao: SnapshotDao[T],
  fileResourceDao: FileResourceDao[T],
  storageConfiguration: StorageConfiguration
)(using transaction: T ~> F)
    extends VideoEnrichmentService[F] {
  private val logger = Logger[VideoEnrichmentServiceImpl[F, T]]

  override val snapshotMediaType: MediaType = MediaType.image.jpeg

  /** Takes the snapshots of the video, replacing the ones it has. Existing snapshots are only replaced once all the new
    * ones have been taken, so a failure leaves them as they were. A video without any keeps the ones taken before a
    * failure, as some snapshots are better than none.
    */
  override def videoSnapshots(video: Video): F[List[Snapshot]] =
    logger
      .info[F](s"Taking video snapshots for id=${video.videoMetadata.id}")
      .productR(transaction(snapshotDao.findByVideo(video.videoMetadata.id, None)))
      .flatMap { existingSnapshots =>
        if (existingSnapshots.isEmpty)
          snapshotTimestamps(video).traverse { videoTimestamp =>
            snapshotPath(video, videoTimestamp)
              .flatMap(takeSnapshot(video, videoTimestamp, _))
              .flatTap(snapshot => transaction(insertSnapshot(snapshot)))
          }
        else replaceSnapshots(video)
      }
      .productL {
        logger.info[F](s"Completed video snapshots for id=${video.videoMetadata.id}")
      }

  override def snapshotFileResource(
    videoPath: String,
    snapshotPath: String,
    videoTimestamp: FiniteDuration
  ): F[FileResource] =
    videoSnapshotService.takeSnapshot(videoPath, videoTimestamp, snapshotPath)

  private def snapshotTimestamps(video: Video): List[FiniteDuration] =
    VideoEnrichmentService.snapshotTimestamps(video, VideoEnrichmentService.SnapshotCount).toList

  private def replaceSnapshots(video: Video): F[List[Snapshot]] =
    // The files written so far that no snapshot in the database refers to
    Ref.of[F, List[String]](List.empty).flatMap { unsavedPaths =>
      snapshotTimestamps(video)
        .traverse { videoTimestamp =>
          for {
            path <- snapshotPath(video, videoTimestamp)
            _ <- unsavedPaths.update(path :: _)
            snapshot <- takeSnapshot(video, videoTimestamp, path)
          } yield snapshot
        }
        .flatMap { newSnapshots =>
          // Not cancelable between the two, as the files of saved snapshots would be deleted
          transaction(saveReplacement(video.videoMetadata.id, newSnapshots))
            .productL(unsavedPaths.set(List.empty))
            .uncancelable
            .flatMap(replacedSnapshots => deleteFiles(replacedSnapshots.map(_.fileResource.path).toList))
            .as(newSnapshots)
        }
        .guarantee(unsavedPaths.get.flatMap(deleteFiles))
    }

  /** Returns the snapshots that were replaced. */
  private def saveReplacement(videoId: String, newSnapshots: List[Snapshot]): T[Seq[Snapshot]] =
    for {
      replacedSnapshots <- snapshotDao.findByVideo(videoId, None)
      _ <- snapshotDao.deleteByVideo(videoId)
      _ <- replacedSnapshots.traverse(snapshot => fileResourceDao.deleteById(snapshot.fileResource.id))
      _ <- newSnapshots.traverse(insertSnapshot)
    } yield replacedSnapshots

  // A file that is left behind does no harm, so it does not fail the snapshots
  private def deleteFiles(paths: List[String]): F[Unit] =
    paths.traverse_ { path =>
      repositoryService.delete(path).void.handleErrorWith { throwable =>
        logger.error[F](s"Unable to delete snapshot file $path", throwable)
      }
    }

  private def snapshotPath(video: Video, videoTimestamp: FiniteDuration): F[String] =
    RandomGenerator[F, UUID].generate.map(_.toString.take(5)).map { suffix =>
      s"${storageConfiguration.imageFolder}/${video.videoMetadata.id}-snapshot-${videoTimestamp.toMillis}-$suffix.${snapshotMediaType.subType}"
    }

  private def takeSnapshot(video: Video, videoTimestamp: FiniteDuration, path: String): F[Snapshot] =
    snapshotFileResource(video.fileResource.path, path, videoTimestamp)
      .map(fileResource => Snapshot(video.videoMetadata.id, fileResource, videoTimestamp))

  private def insertSnapshot(snapshot: Snapshot): T[Int] =
    fileResourceDao.insert(snapshot.fileResource).productR(snapshotDao.insert(snapshot))
}
