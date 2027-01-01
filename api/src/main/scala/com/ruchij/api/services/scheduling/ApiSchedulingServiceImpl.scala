package com.ruchij.api.services.scheduling

import cats.data.{NonEmptyList, OptionT}
import cats.effect.Async
import cats.implicits.*
import cats.{Applicative, ApplicativeError, MonadThrow, ~>}
import com.ruchij.api.exceptions.AuthorizationException
import com.ruchij.core.services.config.models.ApiConfigKey
import com.ruchij.api.services.fallback.FallbackSyncRequester
import com.ruchij.api.services.scheduling.models.{ScheduledVideoDeletion, ScheduledVideoResult}
import com.ruchij.core.daos.permission.VideoPermissionDao
import com.ruchij.core.daos.permission.models.VideoPermission
import com.ruchij.core.daos.scheduling.SchedulingDao
import com.ruchij.core.daos.scheduling.SchedulingDao.notFound
import com.ruchij.core.daos.scheduling.models.{RangeValue, ScheduledVideoDownload, SchedulingStatus}
import com.ruchij.core.daos.title.VideoTitleDao
import com.ruchij.core.daos.title.models.VideoTitle
import com.ruchij.core.daos.videometadata.models.{VideoMetadata, VideoSite}
import com.ruchij.core.daos.workers.models.WorkerStatus
import com.ruchij.core.exceptions.ValidationException
import com.ruchij.core.logging.Logger
import com.ruchij.core.messaging.Publisher
import com.ruchij.core.services.config.ConfigurationService
import com.ruchij.core.services.models.{Order, SortBy}
import com.ruchij.core.services.scheduling.models.WorkerStatusUpdate
import com.ruchij.core.services.video.VideoAnalysisService
import com.ruchij.core.types.Clock
import fs2.Stream
import org.http4s.Uri

import java.time.Instant
import scala.concurrent.duration.FiniteDuration

class ApiSchedulingServiceImpl[F[_]: Async: Clock, T[_]: MonadThrow](
  videoAnalysisService: VideoAnalysisService[F],
  scheduledVideoDownloadPublisher: Publisher[F, ScheduledVideoDownload],
  scheduledVideoDeletionPublisher: Publisher[F, ScheduledVideoDeletion],
  workerStatusPublisher: Publisher[F, WorkerStatusUpdate],
  fallbackSyncRequester: FallbackSyncRequester[F],
  configurationService: ConfigurationService[F, ApiConfigKey],
  schedulingDao: SchedulingDao[T],
  videoTitleDao: VideoTitleDao[T],
  videoPermissionDao: VideoPermissionDao[T]
)(using transaction: T ~> F)
    extends ApiSchedulingService[F] {

  private val logger = Logger[ApiSchedulingServiceImpl[F, T]]

  override def schedule(uri: Uri, userId: String): F[ScheduledVideoResult] =
    VideoSite
      .processUri[F](uri)
      .flatMap { processedUri =>
        transaction {
          schedulingDao.search(
            None,
            Some(NonEmptyList.of(processedUri)),
            RangeValue.all[FiniteDuration],
            RangeValue.all[Long],
            0,
            1,
            SortBy.Date,
            Order.Descending,
            None,
            None,
            None
          )
        }.map(_.toList)
          .flatMap {
            case Nil => newScheduledVideoDownload(processedUri, userId)

            case scheduledVideoDownload :: _ => scheduleExisting(scheduledVideoDownload, userId)
          }
      }

  private def scheduleExisting(existing: ScheduledVideoDownload, userId: String): F[ScheduledVideoResult] =
    if (existing.status == SchedulingStatus.Deleted) rescheduleDeleted(existing, userId)
    else
      existingScheduledVideoDownload(existing.videoMetadata, userId)
        .flatTap { created =>
          fallbackSyncRequester.request(existing.videoMetadata.id).whenA(created)
        }
        .map { created =>
          if (created) ScheduledVideoResult.NewlyScheduled(existing)
          else ScheduledVideoResult.AlreadyScheduled(existing)
        }

  /** Schedules a download that an admin has deleted, but that batch has not removed yet */
  private def rescheduleDeleted(deleted: ScheduledVideoDownload, userId: String): F[ScheduledVideoResult] =
    Clock[F].timestamp
      .flatMap { timestamp =>
        transaction {
          OptionT(schedulingDao.rescheduleDeletedById(deleted.videoMetadata.id, timestamp))
            .semiflatTap(rescheduled => grantAccess(rescheduled.videoMetadata, userId, timestamp))
            .value
        }
      }
      .flatMap {
        case Some(rescheduled) =>
          scheduledVideoDownloadPublisher
            .publishOne(rescheduled)
            .as[ScheduledVideoResult](ScheduledVideoResult.NewlyScheduled(rescheduled))

        // Batch has removed it, or another request has rescheduled it, in the meantime
        case None => schedule(deleted.videoMetadata.url, userId)
      }

  override def retryFailed(maybeUserId: Option[String]): F[Seq[ScheduledVideoDownload]] =
    Clock[F].timestamp
      .flatMap { timestamp =>
        transaction(schedulingDao.retryErroredScheduledDownloads(maybeUserId, timestamp))
      }
      .flatTap { scheduledVideoDownloads =>
        scheduledVideoDownloadPublisher.publish(Stream.emits(scheduledVideoDownloads)).compile.drain
      }

  private def existingScheduledVideoDownload(videoMetadata: VideoMetadata, userId: String): F[Boolean] =
    for {
      timestamp <- Clock[F].timestamp

      result <- transaction(grantAccess(videoMetadata, userId, timestamp))
    } yield result

  private def grantAccess(videoMetadata: VideoMetadata, userId: String, timestamp: Instant): T[Boolean] =
    videoPermissionDao
      .insert(VideoPermission(timestamp, videoMetadata.id, userId))
      .product(videoTitleDao.insert(VideoTitle(videoMetadata.id, userId, videoMetadata.title)))
      .map { case (permissionInsertCount, titleInsertCount) => permissionInsertCount + titleInsertCount > 0 }

  private def newScheduledVideoDownload(uri: Uri, userId: String): F[ScheduledVideoResult] =
    for {
      videoMetadataResult <- videoAnalysisService.metadata(uri)
      timestamp <- Clock[F].timestamp

      scheduledVideoDownload = ScheduledVideoDownload(
        timestamp,
        timestamp,
        SchedulingStatus.Queued,
        0,
        videoMetadataResult.value,
        None,
        None
      )

      isNew <- transaction {
        schedulingDao
          .insert(scheduledVideoDownload)
          .flatMap { insertCount =>
            if (insertCount == 0) Applicative[T].pure(false)
            else
              videoTitleDao
                .insert {
                  VideoTitle(
                    scheduledVideoDownload.videoMetadata.id,
                    userId,
                    scheduledVideoDownload.videoMetadata.title
                  )
                }
                .product {
                  videoPermissionDao.insert(VideoPermission(timestamp, scheduledVideoDownload.videoMetadata.id, userId))
                }
                .as(true)
          }
      }

      result <-
        if (isNew)
          logger
            .info[F](s"Scheduled to download video at $uri")
            .productR(scheduledVideoDownloadPublisher.publishOne(scheduledVideoDownload))
            .as[ScheduledVideoResult](ScheduledVideoResult.NewlyScheduled(scheduledVideoDownload))
        else
          // A concurrent request scheduled the same video between the search and the insert
          getById(scheduledVideoDownload.videoMetadata.id, None)
            .flatMap(existing => scheduleExisting(existing, userId))
    } yield result

  override def search(
    term: Option[String],
    maybeVideoUrls: Option[NonEmptyList[Uri]],
    durationRange: RangeValue[FiniteDuration],
    sizeRange: RangeValue[Long],
    pageNumber: Int,
    pageSize: Int,
    sortBy: SortBy,
    order: Order,
    schedulingStatuses: Option[NonEmptyList[SchedulingStatus]],
    videoSites: Option[NonEmptyList[VideoSite]],
    maybeUserId: Option[String]
  ): F[Seq[ScheduledVideoDownload]] =
    if (sortBy == SortBy.WatchTime)
      ApplicativeError[F, Throwable].raiseError {
        ValidationException("Searching for scheduled videos by watch_time is not valid")
      }
    else
      maybeVideoUrls
        .traverse(_.traverse(videoUrl => VideoSite.processUri[F](videoUrl)))
        .flatMap { maybeProcessedUrls =>
          transaction(
            schedulingDao.search(
              term,
              maybeProcessedUrls,
              durationRange,
              sizeRange,
              pageNumber,
              pageSize,
              sortBy,
              order,
              schedulingStatuses,
              videoSites,
              maybeUserId
            )
          )
        }

  override def updateSchedulingStatus(
    id: String,
    status: SchedulingStatus,
    maybeUserId: Option[String]
  ): F[ScheduledVideoDownload] =
    for {
      _ <- maybeUserId.traverse_(userId => getById(id, Some(userId)))
      fromStatuses <- ApiSchedulingServiceImpl.ValidTransitions.get(status).liftTo[F] {
        ValidationException(s"Unable to change the status of a scheduled video download to $status")
      }
      timestamp <- Clock[F].timestamp

      // A user may pause a download only while no other user is waiting for it
      maybeSoleUserId = if (status == SchedulingStatus.Paused) maybeUserId else None

      updated <- OptionT {
        transaction(schedulingDao.transitionSchedulingStatusById(id, fromStatuses, status, timestamp, maybeSoleUserId))
      }.getOrElseF {
        getById(id, maybeUserId).flatMap { current =>
          ApplicativeError[F, Throwable].raiseError[ScheduledVideoDownload] {
            if (maybeSoleUserId.nonEmpty && fromStatuses.toList.contains(current.status))
              AuthorizationException("Unable to pause a scheduled video download that other users are waiting for")
            else ValidationException(s"Unable to change the status from ${current.status} to $status")
          }
        }
      }

      _ <- scheduledVideoDownloadPublisher.publishOne(updated)
    } yield updated

  override def getById(id: String, maybeUserId: Option[String]): F[ScheduledVideoDownload] =
    OptionT(transaction(schedulingDao.getById(id, maybeUserId)))
      .getOrElseF {
        ApplicativeError[F, Throwable].raiseError(notFound(id))
      }

  override def updateWorkerStatus(workerStatus: WorkerStatus): F[Unit] =
    configurationService
      .put(ApiConfigKey.WorkerStatus, workerStatus)
      .productR {
        workerStatusPublisher.publishOne(WorkerStatusUpdate(workerStatus))
      }

  override val getWorkerStatus: F[WorkerStatus] =
    configurationService
      .get[WorkerStatus](ApiConfigKey.WorkerStatus)
      .map(_.getOrElse(WorkerStatus.Available))

  override def updateDownloadProgress(
    id: String,
    timestamp: Instant,
    downloadedBytes: Long
  ): F[ScheduledVideoDownload] =
    OptionT { transaction { schedulingDao.updateDownloadProgress(id, downloadedBytes, timestamp) } }
      .getOrElseF {
        logger
          .warn[F](
            s"Ignored download progress update for id=$id, timestamp=$timestamp, downloadedBytes=$downloadedBytes"
          )
          .productR(getById(id, None))
      }

  override def hasPermission(id: String, userId: String): F[Boolean] =
    transaction(videoPermissionDao.find(Some(userId), Some(id))).map(_.nonEmpty)

  override def deleteById(id: String, maybeUserId: Option[String]): F[ScheduledVideoDownload] =
    Clock[F].timestamp.flatMap { timestamp =>
      transaction {
        OptionT(schedulingDao.getById(id, maybeUserId))
          .getOrElseF(ApplicativeError[T, Throwable].raiseError(notFound(id)))
          .flatTap { scheduledVideoDownload =>
            if (ApiSchedulingServiceImpl.DeletableStatuses.toList.contains(scheduledVideoDownload.status))
              Applicative[T].unit
            else notDeletable
          }
          // Batch removes the download. The deletion is saved as well as published, so that it is not lost if batch is
          // not running.
          .flatTap { _ =>
            OptionT(
              schedulingDao.transitionSchedulingStatusById(
                id,
                ApiSchedulingServiceImpl.DeletableStatuses,
                SchedulingStatus.Deleted,
                timestamp,
                None
              )
            )
              .getOrElseF(notDeletable)
              .void
              .whenA(maybeUserId.isEmpty)
          }
          // An admin's delete removes every user's permission, so the users are collected first to be told of it
          .product {
            maybeUserId.fold(videoPermissionDao.find(None, Some(id))) { _ =>
              Applicative[T].pure(Seq.empty[VideoPermission])
            }
          }
          .productL(videoPermissionDao.delete(maybeUserId, Some(id)))
          .productL(videoTitleDao.delete(Some(id), maybeUserId))
      }
        .flatMap { case (scheduledVideoDownload, permissions) =>
          if (maybeUserId.isEmpty) {
            val deleted = scheduledVideoDownload.copy(lastUpdatedAt = timestamp, status = SchedulingStatus.Deleted)
            val userIds = permissions.map(_.userId).distinct.sorted.toList

            scheduledVideoDownloadPublisher
              .publishOne(deleted)
              .productR(scheduledVideoDeletionPublisher.publishOne(ScheduledVideoDeletion(deleted, userIds)))
              .as(deleted)
          } else
            fallbackSyncRequester.request(scheduledVideoDownload.videoMetadata.id).as(scheduledVideoDownload)
        }
    }

  private def notDeletable[A]: T[A] =
    ApplicativeError[T, Throwable].raiseError {
      ValidationException("Unable to delete scheduled video downloads that are completed or downloaded")
    }
}

object ApiSchedulingServiceImpl {

  /** The statuses a scheduled video download may be changed from, by the status it is changed to. These are the changes
    * the front-end offers. In particular a completed or downloaded video is never queued to download again.
    */
  val ValidTransitions: Map[SchedulingStatus, NonEmptyList[SchedulingStatus]] =
    Map(
      SchedulingStatus.Paused -> NonEmptyList.of(
        SchedulingStatus.Queued,
        SchedulingStatus.Acquired,
        SchedulingStatus.Active,
        SchedulingStatus.Stale,
        SchedulingStatus.WorkersPaused
      ),
      SchedulingStatus.Queued -> NonEmptyList.of(SchedulingStatus.Paused, SchedulingStatus.Error)
    )

  /** Includes Deleted, so that a deletion that could not be published can be requested again */
  private val DeletableStatuses: NonEmptyList[SchedulingStatus] =
    NonEmptyList.of(
      SchedulingStatus.Queued,
      SchedulingStatus.Acquired,
      SchedulingStatus.Active,
      SchedulingStatus.Stale,
      SchedulingStatus.Error,
      SchedulingStatus.WorkersPaused,
      SchedulingStatus.Paused,
      SchedulingStatus.Deleted
    )
}
