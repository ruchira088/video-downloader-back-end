package com.ruchij.api.services.scheduling

import cats.data.NonEmptyList
import cats.effect.IO
import cats.~>
import com.ruchij.core.services.config.models.ApiConfigKey
import com.ruchij.api.services.fallback.PublishingFallbackSyncRequester
import com.ruchij.api.services.fallback.models.FallbackSyncRequest
import com.ruchij.api.services.scheduling.models.{ScheduledVideoDeletion, ScheduledVideoResult}
import com.ruchij.core.daos.permission.VideoPermissionDao
import com.ruchij.core.daos.permission.models.VideoPermission
import com.ruchij.core.daos.resource.models.FileResource
import com.ruchij.core.daos.scheduling.SchedulingDao
import com.ruchij.core.daos.scheduling.models.{RangeValue, ScheduledVideoDownload, SchedulingStatus}
import com.ruchij.core.daos.title.VideoTitleDao
import com.ruchij.core.daos.title.models.VideoTitle
import com.ruchij.core.daos.videometadata.models.{VideoMetadata, VideoSite}
import com.ruchij.core.daos.workers.models.WorkerStatus
import com.ruchij.core.exceptions.{ResourceNotFoundException, ValidationException}
import com.ruchij.core.kv.codecs.{KVCodec, KVDecoder}
import com.ruchij.core.messaging.Publisher
import com.ruchij.core.services.config.ConfigurationService
import com.ruchij.core.services.models.{Order, SortBy}
import com.ruchij.core.services.scheduling.models.WorkerStatusUpdate
import com.ruchij.core.services.video.VideoAnalysisService
import com.ruchij.core.services.video.VideoAnalysisService.{NewlyCreated, VideoMetadataResult}
import com.ruchij.core.services.video.models.VideoAnalysisResult
import com.ruchij.core.test.IOSupport.{error, runIO}
import com.ruchij.core.test.Providers
import com.ruchij.core.types.{Clock, TimeUtils}
import org.http4s.implicits.*
import org.http4s.{MediaType, Uri}
import java.time.Instant
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.collection.mutable
import scala.concurrent.duration.*

class ApiSchedulingServiceImplSpec extends AnyFlatSpec with Matchers {
  import ApiSchedulingServiceImplSpec.SearchCall

  private val timestamp = TimeUtils.instantOf(2024, 5, 15, 10, 30)

  given transaction: (IO ~> IO) = new (IO ~> IO) {
    override def apply[A](fa: IO[A]): IO[A] = fa
  }

  private val sampleThumbnail =
    FileResource("thumbnail-1", timestamp, "/thumbnails/thumb1.jpg", MediaType.image.jpeg, 50000L)

  private val sampleVideoMetadata = VideoMetadata(
    uri"https://example.com/video1",
    "video-1",
    VideoSite.YTDownloaderSite("youtube"),
    "Sample Video",
    10.minutes,
    1024 * 1024 * 100L,
    sampleThumbnail
  )

  private val sampleScheduledVideoDownload =
    ScheduledVideoDownload(timestamp, timestamp, SchedulingStatus.Queued, 0, sampleVideoMetadata, None, None)

  class StubVideoAnalysisService(
    metadataResult: Uri => IO[VideoMetadataResult] = _ => IO.raiseError(new RuntimeException("Not implemented"))
  ) extends VideoAnalysisService[IO] {
    override def metadata(uri: Uri): IO[VideoMetadataResult] = metadataResult(uri)
    override def analyze(uri: Uri): IO[VideoAnalysisResult] = IO.raiseError(new RuntimeException("Not implemented"))
    override def downloadUri(uri: Uri): IO[Uri] = IO.raiseError(new RuntimeException("Not implemented"))
    override def videoDurationFromPath(videoPath: String): IO[FiniteDuration] =
      IO.raiseError(new RuntimeException("Not implemented"))
  }

  class StubPublisher[A] extends Publisher[IO, A] {
    val publishedMessages: mutable.ListBuffer[A] = mutable.ListBuffer.empty[A]

    override val publish: fs2.Pipe[IO, A, Unit] =
      stream => stream.evalMap(a => IO.delay(publishedMessages += a).void)

    override def publishOne(message: A): IO[Unit] =
      IO.delay(publishedMessages += message).void
  }

  class FailingPublisher[A] extends StubPublisher[A] {
    override val publish: fs2.Pipe[IO, A, Unit] =
      stream => stream.evalMap(_ => IO.raiseError(new RuntimeException("Publish failed")))

    override def publishOne(message: A): IO[Unit] = IO.raiseError(new RuntimeException("Publish failed"))
  }

  class StubConfigurationService(storage: mutable.Map[String, WorkerStatus] = mutable.Map.empty)
      extends ConfigurationService[IO, ApiConfigKey] {
    override def get[A: KVDecoder[IO, *]](key: ApiConfigKey[A]): IO[Option[A]] =
      IO.pure(storage.get(key.key).map(_.asInstanceOf[A]))

    override def put[A: KVCodec[IO, *]](key: ApiConfigKey[A], value: A): IO[Option[A]] =
      IO.delay {
        val old = storage.get(key.key).map(_.asInstanceOf[A])
        storage.put(key.key, value.asInstanceOf[WorkerStatus])
        old
      }

    override def delete[A: KVDecoder[IO, *]](key: ApiConfigKey[A]): IO[Option[A]] =
      IO.delay { storage.remove(key.key).map(_.asInstanceOf[A]) }
  }

  class StubSchedulingDao(
    searchResult: Seq[ScheduledVideoDownload] = Seq.empty,
    getByIdResult: (String, Option[String]) => Option[ScheduledVideoDownload] = (_, _) => None,
    updateSchedulingStatusResult: Option[ScheduledVideoDownload] = None,
    updateDownloadProgressResult: Option[ScheduledVideoDownload] = None,
    retryErroredResult: Seq[ScheduledVideoDownload] = Seq.empty,
    insertResult: Int = 1
  ) extends SchedulingDao[IO] {
    val searchCalls: mutable.ListBuffer[SearchCall] = mutable.ListBuffer.empty[SearchCall]
    val retryErroredCalls: mutable.ListBuffer[(Option[String], Instant)] = mutable.ListBuffer.empty

    override def insert(scheduledVideoDownload: ScheduledVideoDownload): IO[Int] = IO.pure(insertResult)
    override def getById(id: String, maybeUserId: Option[String]): IO[Option[ScheduledVideoDownload]] =
      IO.pure(getByIdResult(id, maybeUserId))
    override def markScheduledVideoDownloadAsComplete(
      id: String,
      timestamp: Instant
    ): IO[Option[ScheduledVideoDownload]] = IO.pure(None)
    override def updateSchedulingStatusById(
      id: String,
      status: SchedulingStatus,
      timestamp: Instant
    ): IO[Option[ScheduledVideoDownload]] =
      IO.pure(updateSchedulingStatusResult)
    override def transitionSchedulingStatusById(
      id: String,
      from: NonEmptyList[SchedulingStatus],
      to: SchedulingStatus,
      timestamp: Instant,
      maybeSoleUserId: Option[String]
    ): IO[Option[ScheduledVideoDownload]] =
      IO.pure(updateSchedulingStatusResult)
    override def rescheduleDeletedById(id: String, timestamp: Instant): IO[Option[ScheduledVideoDownload]] =
      IO.pure(None)
    override def setErrorById(
      id: String,
      throwable: Throwable,
      timestamp: Instant
    ): IO[Option[ScheduledVideoDownload]] = IO.pure(None)
    override def scheduleRetry(
      id: String,
      throwable: Throwable,
      retryAfter: Instant,
      timestamp: Instant
    ): IO[Option[ScheduledVideoDownload]] = IO.pure(None)
    override def updateSchedulingStatus(from: SchedulingStatus, to: SchedulingStatus): IO[Seq[ScheduledVideoDownload]] =
      IO.pure(Seq.empty)
    override def updateDownloadProgress(
      id: String,
      downloadedBytes: Long,
      timestamp: Instant
    ): IO[Option[ScheduledVideoDownload]] =
      IO.pure(updateDownloadProgressResult)
    override def deleteById(id: String): IO[Int] = IO.pure(1)
    override def search(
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
    ): IO[Seq[ScheduledVideoDownload]] =
      IO.delay {
        searchCalls += SearchCall(
          term,
          videoUrls,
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
      }.as(searchResult)
    override def retryErroredScheduledDownloads(
      maybeUserId: Option[String],
      timestamp: Instant
    ): IO[Seq[ScheduledVideoDownload]] =
      IO.delay(retryErroredCalls += (maybeUserId -> timestamp)).as(retryErroredResult)
    override def staleTask(delay: FiniteDuration, timestamp: Instant): IO[Option[ScheduledVideoDownload]] =
      IO.pure(None)
    override def updateTimedOutTasks(timeout: FiniteDuration, timestamp: Instant): IO[Seq[ScheduledVideoDownload]] =
      IO.pure(Seq.empty)
    override def acquireTask(timestamp: Instant): IO[Option[ScheduledVideoDownload]] = IO.pure(None)
  }

  class StubVideoTitleDao(insertResult: Int = 1) extends VideoTitleDao[IO] {
    override def insert(videoTitle: VideoTitle): IO[Int] = IO.pure(insertResult)
    override def find(videoId: String, userId: String): IO[Option[VideoTitle]] = IO.pure(None)
    override def update(videoId: String, userId: String, title: String): IO[Int] = IO.pure(1)
    override def delete(maybeVideoId: Option[String], maybeUserId: Option[String]): IO[Int] = IO.pure(1)
  }

  class StubVideoPermissionDao(insertResult: Int = 1) extends VideoPermissionDao[IO] {
    override def insert(videoPermission: VideoPermission): IO[Int] = IO.pure(insertResult)
    override def find(userId: Option[String], scheduledVideoId: Option[String]): IO[Seq[VideoPermission]] =
      IO.pure(Seq.empty)
    override def delete(maybeUserId: Option[String], maybeScheduledVideoId: Option[String]): IO[Int] = IO.pure(1)
  }

  private def createService(
    videoAnalysisService: VideoAnalysisService[IO] = new StubVideoAnalysisService(),
    scheduledVideoDownloadPublisher: StubPublisher[ScheduledVideoDownload] =
      new StubPublisher[ScheduledVideoDownload](),
    workerStatusPublisher: StubPublisher[WorkerStatusUpdate] = new StubPublisher[WorkerStatusUpdate](),
    fallbackSyncRequestPublisher: StubPublisher[FallbackSyncRequest] = new StubPublisher[FallbackSyncRequest](),
    configurationService: ConfigurationService[IO, ApiConfigKey] = new StubConfigurationService(),
    schedulingDao: SchedulingDao[IO] = new StubSchedulingDao(),
    videoTitleDao: VideoTitleDao[IO] = new StubVideoTitleDao(),
    videoPermissionDao: VideoPermissionDao[IO] = new StubVideoPermissionDao()
  )(using
    clock: Clock[IO]
  ): (ApiSchedulingServiceImpl[IO, IO], StubPublisher[ScheduledVideoDownload], StubPublisher[WorkerStatusUpdate]) = {
    val service = new ApiSchedulingServiceImpl[IO, IO](
      videoAnalysisService,
      scheduledVideoDownloadPublisher,
      new StubPublisher[ScheduledVideoDeletion](),
      workerStatusPublisher,
      // A long grace period, so a publish always completes before the call returns and the tests can check it
      new PublishingFallbackSyncRequester[IO](fallbackSyncRequestPublisher, IO.unit, gracePeriod = 1.minute),
      configurationService,
      schedulingDao,
      videoTitleDao,
      videoPermissionDao
    )
    (service, scheduledVideoDownloadPublisher, workerStatusPublisher)
  }

  // schedule tests
  "schedule" should "create new scheduled video download when video doesn't exist" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val videoUrl = uri"https://youtube.com/watch?v=abc123"
    val publisher = new StubPublisher[ScheduledVideoDownload]()

    val videoAnalysisService =
      new StubVideoAnalysisService(metadataResult = _ => IO.pure(NewlyCreated(sampleVideoMetadata)))

    val (service, _, _) = createService(
      videoAnalysisService = videoAnalysisService,
      scheduledVideoDownloadPublisher = publisher,
      schedulingDao = new StubSchedulingDao(searchResult = Seq.empty)
    )

    service.schedule(videoUrl, "user-1").map { result =>
      result mustBe a[ScheduledVideoResult.NewlyScheduled]
      result.isNew mustBe true
      publisher.publishedMessages.size mustBe 1
    }
  }

  it should "return AlreadyScheduled when video exists and user already has permission" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val videoUrl = uri"https://youtube.com/watch?v=abc123"
    val publisher = new StubPublisher[ScheduledVideoDownload]()

    val schedulingDao = new StubSchedulingDao(searchResult = Seq(sampleScheduledVideoDownload))

    val (service, _, _) = createService(
      scheduledVideoDownloadPublisher = publisher,
      schedulingDao = schedulingDao,
      videoTitleDao = new StubVideoTitleDao(insertResult = 0),
      videoPermissionDao = new StubVideoPermissionDao(insertResult = 0)
    )

    service.schedule(videoUrl, "user-1").map { result =>
      result mustBe a[ScheduledVideoResult.AlreadyScheduled]
      result.isNew mustBe false
      result.scheduledVideoDownload mustBe sampleScheduledVideoDownload
      publisher.publishedMessages mustBe empty
    }
  }

  it should "return NewlyScheduled when video exists but user doesn't have permission" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val videoUrl = uri"https://youtube.com/watch?v=abc123"
    val publisher = new StubPublisher[ScheduledVideoDownload]()

    val schedulingDao = new StubSchedulingDao(searchResult = Seq(sampleScheduledVideoDownload))

    val (service, _, _) = createService(scheduledVideoDownloadPublisher = publisher, schedulingDao = schedulingDao)

    service.schedule(videoUrl, "user-2").map { result =>
      result mustBe a[ScheduledVideoResult.NewlyScheduled]
      result.isNew mustBe true
      result.scheduledVideoDownload mustBe sampleScheduledVideoDownload
      publisher.publishedMessages mustBe empty
    }
  }

  it should "return AlreadyScheduled without publishing when the insert loses a scheduling race" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val videoUrl = uri"https://youtube.com/watch?v=abc123"
    val publisher = new StubPublisher[ScheduledVideoDownload]()

    val videoAnalysisService =
      new StubVideoAnalysisService(metadataResult = _ => IO.pure(NewlyCreated(sampleVideoMetadata)))

    val schedulingDao = new StubSchedulingDao(
      searchResult = Seq.empty,
      insertResult = 0,
      getByIdResult = (id, _) => if (id == "video-1") Some(sampleScheduledVideoDownload) else None
    )

    val (service, _, _) = createService(
      videoAnalysisService = videoAnalysisService,
      scheduledVideoDownloadPublisher = publisher,
      schedulingDao = schedulingDao,
      videoTitleDao = new StubVideoTitleDao(insertResult = 0),
      videoPermissionDao = new StubVideoPermissionDao(insertResult = 0)
    )

    service.schedule(videoUrl, "user-1").map { result =>
      result mustBe a[ScheduledVideoResult.AlreadyScheduled]
      result.isNew mustBe false
      result.scheduledVideoDownload mustBe sampleScheduledVideoDownload
      publisher.publishedMessages mustBe empty
    }
  }

  it should "return NewlyScheduled without publishing when the insert loses a scheduling race but the user gains access" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val videoUrl = uri"https://youtube.com/watch?v=abc123"
    val publisher = new StubPublisher[ScheduledVideoDownload]()
    val fallbackSyncRequests = new StubPublisher[FallbackSyncRequest]()

    val videoAnalysisService =
      new StubVideoAnalysisService(metadataResult = _ => IO.pure(NewlyCreated(sampleVideoMetadata)))

    val schedulingDao = new StubSchedulingDao(
      searchResult = Seq.empty,
      insertResult = 0,
      getByIdResult = (id, _) => if (id == "video-1") Some(sampleScheduledVideoDownload) else None
    )

    val (service, _, _) = createService(
      videoAnalysisService = videoAnalysisService,
      scheduledVideoDownloadPublisher = publisher,
      fallbackSyncRequestPublisher = fallbackSyncRequests,
      schedulingDao = schedulingDao
    )

    service.schedule(videoUrl, "user-2").map { result =>
      result mustBe a[ScheduledVideoResult.NewlyScheduled]
      result.isNew mustBe true
      result.scheduledVideoDownload mustBe sampleScheduledVideoDownload
      publisher.publishedMessages mustBe empty
      fallbackSyncRequests.publishedMessages.toList mustBe List(
        FallbackSyncRequest(sampleScheduledVideoDownload.videoMetadata.id)
      )
    }
  }

  it should "request a fallback sync when an existing video gains a user" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)
    val fallbackSyncRequests = new StubPublisher[FallbackSyncRequest]()

    val (service, _, _) = createService(
      fallbackSyncRequestPublisher = fallbackSyncRequests,
      schedulingDao = new StubSchedulingDao(searchResult = Seq(sampleScheduledVideoDownload)),
      videoTitleDao = new StubVideoTitleDao(insertResult = 1),
      videoPermissionDao = new StubVideoPermissionDao(insertResult = 1)
    )

    service.schedule(uri"https://youtube.com/watch?v=abc123", "user-2").map { _ =>
      fallbackSyncRequests.publishedMessages.toList mustBe List(
        FallbackSyncRequest(sampleScheduledVideoDownload.videoMetadata.id)
      )
    }
  }

  it should "not request a fallback sync when the user already had the video" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)
    val fallbackSyncRequests = new StubPublisher[FallbackSyncRequest]()

    val (service, _, _) = createService(
      fallbackSyncRequestPublisher = fallbackSyncRequests,
      schedulingDao = new StubSchedulingDao(searchResult = Seq(sampleScheduledVideoDownload)),
      videoTitleDao = new StubVideoTitleDao(insertResult = 0),
      videoPermissionDao = new StubVideoPermissionDao(insertResult = 0)
    )

    service.schedule(uri"https://youtube.com/watch?v=abc123", "user-1").map { _ =>
      fallbackSyncRequests.publishedMessages mustBe empty
    }
  }

  it should "not fail when the fallback sync request publisher fails for an existing video that gains a user" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val (service, _, _) = createService(
      fallbackSyncRequestPublisher = new FailingPublisher[FallbackSyncRequest](),
      schedulingDao = new StubSchedulingDao(searchResult = Seq(sampleScheduledVideoDownload)),
      videoTitleDao = new StubVideoTitleDao(insertResult = 1),
      videoPermissionDao = new StubVideoPermissionDao(insertResult = 1)
    )

    service.schedule(uri"https://youtube.com/watch?v=abc123", "user-2").map { result =>
      result mustBe a[ScheduledVideoResult.NewlyScheduled]
      result.scheduledVideoDownload mustBe sampleScheduledVideoDownload
    }
  }

  // retryFailed tests
  "retryFailed" should "retry failed downloads and publish to stream" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val failedDownload = sampleScheduledVideoDownload.copy(status = SchedulingStatus.Error)
    val publisher = new StubPublisher[ScheduledVideoDownload]()
    val schedulingDao = new StubSchedulingDao(retryErroredResult = Seq(failedDownload))

    val (service, _, _) = createService(scheduledVideoDownloadPublisher = publisher, schedulingDao = schedulingDao)

    service.retryFailed(Some("user-1")).map { result =>
      result mustBe Seq(failedDownload)
      publisher.publishedMessages.toList mustBe List(failedDownload)
      schedulingDao.retryErroredCalls.toList mustBe List(Some("user-1") -> timestamp)
    }
  }

  it should "return empty sequence when no failed downloads" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val publisher = new StubPublisher[ScheduledVideoDownload]()
    val schedulingDao = new StubSchedulingDao(retryErroredResult = Seq.empty)

    val (service, _, _) = createService(scheduledVideoDownloadPublisher = publisher, schedulingDao = schedulingDao)

    service.retryFailed(None).map { result =>
      result mustBe empty
      publisher.publishedMessages mustBe empty
    }
  }

  it should "handle multiple failed downloads" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val failedDownload1 = sampleScheduledVideoDownload.copy(videoMetadata = sampleVideoMetadata.copy(id = "video-1"))
    val failedDownload2 = sampleScheduledVideoDownload.copy(videoMetadata = sampleVideoMetadata.copy(id = "video-2"))

    val publisher = new StubPublisher[ScheduledVideoDownload]()
    val schedulingDao = new StubSchedulingDao(retryErroredResult = Seq(failedDownload1, failedDownload2))

    val (service, _, _) = createService(scheduledVideoDownloadPublisher = publisher, schedulingDao = schedulingDao)

    service.retryFailed(None).map { result =>
      result.size mustBe 2
      publisher.publishedMessages.size mustBe 2
    }
  }

  // search tests
  "search" should "return search results from dao" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(searchResult = Seq(sampleScheduledVideoDownload))
    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service
      .search(
        Some("test"),
        None,
        RangeValue.all[FiniteDuration],
        RangeValue.all[Long],
        0,
        10,
        SortBy.Date,
        Order.Descending,
        None,
        None,
        None
      )
      .map { result =>
        result mustBe Seq(sampleScheduledVideoDownload)
      }
  }

  it should "raise error when sortBy is WatchTime" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val (service, _, _) = createService()

    service
      .search(
        None,
        None,
        RangeValue.all[FiniteDuration],
        RangeValue.all[Long],
        0,
        10,
        SortBy.WatchTime,
        Order.Descending,
        None,
        None,
        None
      )
      .error
      .map { error =>
        error mustBe a[ValidationException]
        error.getMessage must include("watch_time")
      }
  }

  it should "process video URLs before searching" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(searchResult = Seq(sampleScheduledVideoDownload))
    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service
      .search(
        None,
        Some(NonEmptyList.of(uri"https://www.youtube.com/watch?v=abc123&list=PL123&t=42")),
        RangeValue.all[FiniteDuration],
        RangeValue.all[Long],
        0,
        10,
        SortBy.Date,
        Order.Descending,
        None,
        None,
        None
      )
      .map { result =>
        result mustBe Seq(sampleScheduledVideoDownload)
        // YouTube URLs are reduced to their "v" parameter so they match the stored URL
        schedulingDao.searchCalls.toList.map(_.videoUrls) mustBe
          List(Some(NonEmptyList.of(uri"https://www.youtube.com/watch?v=abc123")))
      }
  }

  it should "handle multiple video URLs and filters" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(searchResult = Seq(sampleScheduledVideoDownload))
    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service
      .search(
        None,
        Some(
          NonEmptyList.of(
            uri"https://www.youtube.com/watch?v=abc123&list=PL123",
            uri"https://example.com/videos/def456?quality=hd"
          )
        ),
        RangeValue.all[FiniteDuration],
        RangeValue.all[Long],
        0,
        10,
        SortBy.Title,
        Order.Ascending,
        Some(NonEmptyList.of(SchedulingStatus.Queued)),
        Some(NonEmptyList.of(VideoSite.YTDownloaderSite("youtube"))),
        Some("user-1")
      )
      .map { result =>
        result mustBe Seq(sampleScheduledVideoDownload)
        schedulingDao.searchCalls.toList mustBe List(
          SearchCall(
            None,
            // Only YouTube URLs are rewritten; other sites are passed through unchanged
            Some(
              NonEmptyList
                .of(uri"https://www.youtube.com/watch?v=abc123", uri"https://example.com/videos/def456?quality=hd")
            ),
            RangeValue.all[FiniteDuration],
            RangeValue.all[Long],
            0,
            10,
            SortBy.Title,
            Order.Ascending,
            Some(NonEmptyList.of(SchedulingStatus.Queued)),
            Some(NonEmptyList.of(VideoSite.YTDownloaderSite("youtube"))),
            Some("user-1")
          )
        )
      }
  }

  // updateSchedulingStatus tests
  "updateSchedulingStatus" should "update status and publish" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val updatedDownload = sampleScheduledVideoDownload.copy(status = SchedulingStatus.Queued)
    val publisher = new StubPublisher[ScheduledVideoDownload]()
    val schedulingDao = new StubSchedulingDao(updateSchedulingStatusResult = Some(updatedDownload))

    val (service, _, _) = createService(scheduledVideoDownloadPublisher = publisher, schedulingDao = schedulingDao)

    service.updateSchedulingStatus("video-1", SchedulingStatus.Queued, None).map { result =>
      result mustBe updatedDownload
      publisher.publishedMessages.toList mustBe List(updatedDownload)
    }
  }

  it should "update the status when the user has permission for the download" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val updatedDownload = sampleScheduledVideoDownload.copy(status = SchedulingStatus.Paused)
    val publisher = new StubPublisher[ScheduledVideoDownload]()
    val schedulingDao =
      new StubSchedulingDao(
        getByIdResult = {
          case ("video-1", Some("user-1")) => Some(sampleScheduledVideoDownload)
          case _ => None
        },
        updateSchedulingStatusResult = Some(updatedDownload)
      )

    val (service, _, _) = createService(scheduledVideoDownloadPublisher = publisher, schedulingDao = schedulingDao)

    service.updateSchedulingStatus("video-1", SchedulingStatus.Paused, Some("user-1")).map { result =>
      result mustBe updatedDownload
      publisher.publishedMessages.toList mustBe List(updatedDownload)
    }
  }

  it should "not update the status when the user has no permission for the download" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val publisher = new StubPublisher[ScheduledVideoDownload]()
    val schedulingDao =
      new StubSchedulingDao(
        getByIdResult = {
          case ("video-1", Some("user-1")) => Some(sampleScheduledVideoDownload)
          case _ => None
        },
        updateSchedulingStatusResult = Some(sampleScheduledVideoDownload.copy(status = SchedulingStatus.Paused))
      )

    val (service, _, _) = createService(scheduledVideoDownloadPublisher = publisher, schedulingDao = schedulingDao)

    service.updateSchedulingStatus("video-1", SchedulingStatus.Paused, Some("other-user")).error.map { error =>
      error mustBe a[ResourceNotFoundException]
      publisher.publishedMessages.toList mustBe empty
    }
  }

  it should "raise ResourceNotFoundException when video not found" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(updateSchedulingStatusResult = None)
    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.updateSchedulingStatus("non-existent", SchedulingStatus.Queued, None).error.map { error =>
      error mustBe a[ResourceNotFoundException]
    }
  }

  // getById tests
  "getById" should "return scheduled video download when found" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(getByIdResult =
      (id, _) => if (id == "video-1") Some(sampleScheduledVideoDownload) else None
    )
    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.getById("video-1", None).map { result =>
      result mustBe sampleScheduledVideoDownload
    }
  }

  it should "filter by user ID when provided" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(getByIdResult =
      (id, userId) => if (id == "video-1" && userId.contains("user-1")) Some(sampleScheduledVideoDownload) else None
    )
    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.getById("video-1", Some("user-1")).map { result =>
      result mustBe sampleScheduledVideoDownload
    }
  }

  it should "raise ResourceNotFoundException when not found" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(getByIdResult = (_, _) => None)
    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.getById("non-existent", None).error.map { error =>
      error mustBe a[ResourceNotFoundException]
    }
  }

  // updateWorkerStatus tests
  "updateWorkerStatus" should "update config and publish status update" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val configStorage = mutable.Map.empty[String, WorkerStatus]
    val configService = new StubConfigurationService(configStorage)
    val workerStatusPublisher = new StubPublisher[WorkerStatusUpdate]()

    val (service, _, _) =
      createService(configurationService = configService, workerStatusPublisher = workerStatusPublisher)

    service.updateWorkerStatus(WorkerStatus.Paused).map { _ =>
      workerStatusPublisher.publishedMessages.toList mustBe List(WorkerStatusUpdate(WorkerStatus.Paused))
    }
  }

  // getWorkerStatus tests
  "getWorkerStatus" should "return configured worker status" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val configStorage: mutable.Map[String, WorkerStatus] = mutable.Map("worker-status" -> WorkerStatus.Paused)
    val configService = new StubConfigurationService(configStorage)

    val (service, _, _) = createService(configurationService = configService)

    service.getWorkerStatus.map { status =>
      status mustBe WorkerStatus.Paused
    }
  }

  it should "return Available as default when not configured" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val configService = new StubConfigurationService(mutable.Map.empty)
    val (service, _, _) = createService(configurationService = configService)

    service.getWorkerStatus.map { status =>
      status mustBe WorkerStatus.Available
    }
  }

  // updateDownloadProgress tests
  "updateDownloadProgress" should "update progress successfully" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val updatedDownload = sampleScheduledVideoDownload.copy(downloadedBytes = 1024)
    val schedulingDao = new StubSchedulingDao(updateDownloadProgressResult = Some(updatedDownload))

    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.updateDownloadProgress("video-1", timestamp, 1024).map { result =>
      result mustBe updatedDownload
    }
  }

  it should "fallback to getById when progress update returns None" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(
      updateDownloadProgressResult = None,
      getByIdResult = (id, _) => if (id == "video-1") Some(sampleScheduledVideoDownload) else None
    )

    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.updateDownloadProgress("video-1", timestamp, 1024).map { result =>
      result mustBe sampleScheduledVideoDownload
    }
  }

  // deleteById tests
  "deleteById" should "delete scheduled video download with user filter" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(getByIdResult =
      (id, userId) => if (id == "video-1" && userId.contains("user-1")) Some(sampleScheduledVideoDownload) else None
    )

    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.deleteById("video-1", Some("user-1")).map { result =>
      result mustBe sampleScheduledVideoDownload
    }
  }

  it should "delete and publish for admin (no user ID)" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val publisher = new StubPublisher[ScheduledVideoDownload]()
    val schedulingDao = new StubSchedulingDao(
      getByIdResult = (id, _) => if (id == "video-1") Some(sampleScheduledVideoDownload) else None,
      updateSchedulingStatusResult = Some(sampleScheduledVideoDownload.copy(status = SchedulingStatus.Deleted))
    )

    val (service, _, _) = createService(scheduledVideoDownloadPublisher = publisher, schedulingDao = schedulingDao)

    service.deleteById("video-1", None).map { result =>
      result.status mustBe SchedulingStatus.Deleted
      publisher.publishedMessages.size mustBe 1
      publisher.publishedMessages.head.status mustBe SchedulingStatus.Deleted
    }
  }

  it should "raise ValidationException when trying to delete Completed video" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val completedDownload = sampleScheduledVideoDownload.copy(status = SchedulingStatus.Completed)
    val schedulingDao =
      new StubSchedulingDao(getByIdResult = (id, _) => if (id == "video-1") Some(completedDownload) else None)

    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.deleteById("video-1", None).error.map { error =>
      error mustBe a[ValidationException]
      error.getMessage must include("completed or downloaded")
    }
  }

  it should "raise ValidationException when trying to delete Downloaded video" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val downloadedDownload = sampleScheduledVideoDownload.copy(status = SchedulingStatus.Downloaded)
    val schedulingDao =
      new StubSchedulingDao(getByIdResult = (id, _) => if (id == "video-1") Some(downloadedDownload) else None)

    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.deleteById("video-1", None).error.map { error =>
      error mustBe a[ValidationException]
      error.getMessage must include("completed or downloaded")
    }
  }

  it should "not delete a video that completes while it is being deleted" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val publisher = new StubPublisher[ScheduledVideoDownload]()
    val schedulingDao =
      new StubSchedulingDao(
        getByIdResult = (_, _) => Some(sampleScheduledVideoDownload),
        updateSchedulingStatusResult = None
      )

    val (service, _, _) = createService(scheduledVideoDownloadPublisher = publisher, schedulingDao = schedulingDao)

    service.deleteById("video-1", None).error.map { error =>
      error mustBe a[ValidationException]
      publisher.publishedMessages mustBe empty
    }
  }

  it should "raise ResourceNotFoundException when video not found" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val schedulingDao = new StubSchedulingDao(getByIdResult = (_, _) => None)
    val (service, _, _) = createService(schedulingDao = schedulingDao)

    service.deleteById("non-existent", None).error.map { error =>
      error mustBe a[ResourceNotFoundException]
    }
  }

  it should "request a fallback sync when a user removes their copy" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)
    val fallbackSyncRequests = new StubPublisher[FallbackSyncRequest]()

    val (service, _, _) = createService(
      fallbackSyncRequestPublisher = fallbackSyncRequests,
      schedulingDao = new StubSchedulingDao(getByIdResult = (_, _) => Some(sampleScheduledVideoDownload))
    )

    service.deleteById(sampleScheduledVideoDownload.videoMetadata.id, Some("user-1")).map { _ =>
      fallbackSyncRequests.publishedMessages.toList mustBe List(
        FallbackSyncRequest(sampleScheduledVideoDownload.videoMetadata.id)
      )
    }
  }

  it should "not fail when the fallback sync request publisher fails for a non-admin delete" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val (service, _, _) = createService(
      fallbackSyncRequestPublisher = new FailingPublisher[FallbackSyncRequest](),
      schedulingDao = new StubSchedulingDao(getByIdResult = (_, _) => Some(sampleScheduledVideoDownload))
    )

    service.deleteById(sampleScheduledVideoDownload.videoMetadata.id, Some("user-1")).map { result =>
      result mustBe sampleScheduledVideoDownload
    }
  }

  "hasPermission" should "be true only when the user has a permission for the scheduled video" in runIO {
    given clock: Clock[IO] = Providers.stubClock[IO](timestamp)

    val videoPermissionDao = new StubVideoPermissionDao() {
      override def find(userId: Option[String], scheduledVideoId: Option[String]): IO[Seq[VideoPermission]] =
        IO.pure {
          if (userId.contains("user-1") && scheduledVideoId.contains("video-1"))
            Seq(VideoPermission(timestamp, "video-1", "user-1"))
          else Seq.empty
        }
    }

    val (service, _, _) = createService(videoPermissionDao = videoPermissionDao)

    for {
      owned <- service.hasPermission("video-1", "user-1")
      notOwned <- service.hasPermission("video-1", "user-2")
    } yield {
      owned mustBe true
      notOwned mustBe false
    }
  }
}

object ApiSchedulingServiceImplSpec {
  final case class SearchCall(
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
  )
}
