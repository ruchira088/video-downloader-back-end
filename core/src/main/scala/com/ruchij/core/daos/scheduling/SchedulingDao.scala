package com.ruchij.core.daos.scheduling

import cats.data.NonEmptyList
import com.ruchij.core.daos.scheduling.models.{RangeValue, ScheduledVideoDownload, SchedulingStatus}
import com.ruchij.core.daos.videometadata.models.VideoSite
import com.ruchij.core.exceptions.ResourceNotFoundException
import com.ruchij.core.services.models.{Order, SortBy}
import org.http4s.Uri
import java.time.Instant

import scala.concurrent.duration.FiniteDuration

trait SchedulingDao[F[_]] {

  /** Returns 0 if a scheduled download already exists for the video */
  def insert(scheduledVideoDownload: ScheduledVideoDownload): F[Int]

  def getById(id: String, maybeUserId: Option[String]): F[Option[ScheduledVideoDownload]]

  def markScheduledVideoDownloadAsComplete(id: String, timestamp: Instant): F[Option[ScheduledVideoDownload]]

  def updateSchedulingStatusById(
    id: String,
    status: SchedulingStatus,
    timestamp: Instant
  ): F[Option[ScheduledVideoDownload]]

  /** Like updateSchedulingStatusById, but only changes a download whose status is one of `from` and, when a sole user
    * ID is given, that no other user has permission for. Returns None when nothing was changed.
    */
  def transitionSchedulingStatusById(
    id: String,
    from: NonEmptyList[SchedulingStatus],
    to: SchedulingStatus,
    timestamp: Instant,
    maybeSoleUserId: Option[String]
  ): F[Option[ScheduledVideoDownload]]

  /** Queues a download that is marked as Deleted, but has not been removed yet, as if it was newly scheduled. Returns
    * None, without changing anything, if the download does not exist or is not marked as Deleted.
    */
  def rescheduleDeletedById(id: String, timestamp: Instant): F[Option[ScheduledVideoDownload]]

  def setErrorById(id: String, throwable: Throwable, timestamp: Instant): F[Option[ScheduledVideoDownload]]

  def scheduleRetry(
    id: String,
    throwable: Throwable,
    retryAfter: Instant,
    timestamp: Instant
  ): F[Option[ScheduledVideoDownload]]

  def updateSchedulingStatus(from: SchedulingStatus, to: SchedulingStatus): F[Seq[ScheduledVideoDownload]]

  def updateDownloadProgress(id: String, downloadedBytes: Long, timestamp: Instant): F[Option[ScheduledVideoDownload]]

  def deleteById(id: String): F[Int]

  def search(
    term: Option[String],
    videoUrls: Option[NonEmptyList[Uri]],
    durationRange: RangeValue[FiniteDuration],
    sizeRange: RangeValue[Long],
    pageNumber: Int,
    pageSize: Int,
    sortBy: SortBy,
    order: Order,
    schedulingStatuses: Option[NonEmptyList[SchedulingStatus]],
    videoSites: Option[NonEmptyList[VideoSite]],
    maybeUserId: Option[String]
  ): F[Seq[ScheduledVideoDownload]]

  def retryErroredScheduledDownloads(maybeUserId: Option[String], timestamp: Instant): F[Seq[ScheduledVideoDownload]]

  def staleTask(delay: FiniteDuration, timestamp: Instant): F[Option[ScheduledVideoDownload]]

  def updateTimedOutTasks(timeout: FiniteDuration, timestamp: Instant): F[Seq[ScheduledVideoDownload]]

  def acquireTask(timestamp: Instant): F[Option[ScheduledVideoDownload]]
}

object SchedulingDao {
  def notFound(id: String): ResourceNotFoundException =
    ResourceNotFoundException(s"Unable to find scheduled video download with ID = $id")
}
