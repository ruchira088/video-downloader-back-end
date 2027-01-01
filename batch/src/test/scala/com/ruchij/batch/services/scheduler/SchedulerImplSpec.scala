package com.ruchij.batch.services.scheduler

import cats.arrow.FunctionK
import cats.data.OptionT
import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.implicits.*
import cats.{Foldable, Functor, ~>}
import com.ruchij.batch.config.WorkerConfiguration
import com.ruchij.batch.daos.workers.WorkerDao
import com.ruchij.batch.daos.workers.models.Worker
import com.ruchij.batch.services.detection.BatchDuplicateDetectionService
import com.ruchij.batch.services.scheduling.BatchSchedulingService
import com.ruchij.batch.services.sync.SynchronizationService
import com.ruchij.batch.services.sync.models.SynchronizationResult
import com.ruchij.batch.services.video.BatchVideoService
import com.ruchij.batch.services.worker.WorkExecutor
import com.ruchij.core.commands.ScanVideosCommand
import com.ruchij.core.daos.messaging.MessageDao
import com.ruchij.core.daos.resource.models.FileResource
import com.ruchij.core.daos.scheduling.models.{ScheduledVideoDownload, SchedulingStatus}
import com.ruchij.core.daos.video.models.Video
import com.ruchij.core.daos.videometadata.models.{VideoMetadata, VideoSite}
import com.ruchij.core.daos.videowatchhistory.models.DetailedVideoWatchHistory
import com.ruchij.core.daos.workers.models.WorkerStatus
import com.ruchij.core.exceptions.ResourceNotFoundException
import com.ruchij.core.messaging.Subscriber
import com.ruchij.core.messaging.models.VideoWatchMetric
import com.ruchij.core.services.scheduling.models.WorkerStatusUpdate
import com.ruchij.core.services.video.VideoWatchHistoryService
import com.ruchij.batch.services.scheduler.Scheduler.PausedVideoDownload
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.types.Clock
import com.ruchij.core.types.TimeUtils
import fs2.Stream
import org.http4s.{MediaType, Uri}
import java.time.{Instant, LocalTime, ZoneId, ZoneOffset}
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*

class SchedulerImplSpec extends AnyFlatSpec with MockFactory with Matchers {

  val testTimestamp = TimeUtils.instantOf(2024, 5, 15, 14, 30)

  // Stub implementations for testing
  class StubBatchSchedulingService(
    workerStatusUpdates: Stream[IO, WorkerStatusUpdate] = Stream.empty,
    scheduledVideoDownloadUpdates: Stream[IO, ScheduledVideoDownload] = Stream.empty
  ) extends BatchSchedulingService[IO] {
    @volatile var acquiredTasks: List[ScheduledVideoDownload] = List.empty
    @volatile var staleTasks: List[ScheduledVideoDownload] = List.empty
    @volatile var deletedIds: List[String] = List.empty
    @volatile var publishedIds: List[String] = List.empty
    @volatile var erroredTasks: List[(String, Throwable)] = List.empty
    @volatile var statusUpdates: List[(String, SchedulingStatus)] = List.empty
    @volatile var guardedStatusUpdates: List[(String, Set[SchedulingStatus], SchedulingStatus)] = List.empty
    @volatile var bulkStatusUpdates: List[(SchedulingStatus, SchedulingStatus)] = List.empty
    @volatile var downloadProgressUpdates: List[(String, Long)] = List.empty

    override val acquireTask: OptionT[IO, ScheduledVideoDownload] =
      OptionT(IO.delay(acquiredTasks.headOption))

    override val staleTask: OptionT[IO, ScheduledVideoDownload] =
      OptionT(IO.delay(staleTasks.headOption))

    override def publishScheduledVideoDownload(id: String): IO[ScheduledVideoDownload] = {
      publishedIds = publishedIds :+ id
      IO.fromOption((acquiredTasks ++ staleTasks).find(_.videoMetadata.id == id))(
        new NoSuchElementException(s"Unknown scheduled video download: $id")
      )
    }

    override val pendingDeletions: IO[Seq[ScheduledVideoDownload]] = IO.pure(Seq.empty)

    override def deleteById(id: String): IO[Option[ScheduledVideoDownload]] = {
      deletedIds = deletedIds :+ id
      IO.raiseError(new NotImplementedError("deleteById stub"))
    }

    override def recordFailure(id: String, throwable: Throwable): IO[Option[ScheduledVideoDownload]] = {
      erroredTasks = erroredTasks :+ (id, throwable)
      IO.pure(Some(createScheduledVideoDownload(id, SchedulingStatus.Error)))
    }

    override def transitionSchedulingStatusById(
      id: String,
      from: Set[SchedulingStatus],
      to: SchedulingStatus
    ): IO[Option[ScheduledVideoDownload]] = {
      guardedStatusUpdates = guardedStatusUpdates :+ (id, from, to)
      IO.pure(Some(createScheduledVideoDownload(id, to)))
    }

    override def updateSchedulingStatusById(
      id: String,
      schedulingStatus: SchedulingStatus
    ): IO[ScheduledVideoDownload] = {
      statusUpdates = statusUpdates :+ (id, schedulingStatus)
      IO.pure(createScheduledVideoDownload(id, schedulingStatus))
    }

    override def updateSchedulingStatus(
      from: SchedulingStatus,
      to: SchedulingStatus
    ): IO[Seq[ScheduledVideoDownload]] = {
      bulkStatusUpdates = bulkStatusUpdates :+ (from, to)
      IO.pure(Seq.empty)
    }

    override def updateTimedOutTasks(timeout: FiniteDuration): IO[Seq[ScheduledVideoDownload]] =
      IO.pure(Seq.empty)

    override def completeScheduledVideoDownload(id: String): IO[ScheduledVideoDownload] =
      IO.raiseError(new NotImplementedError("completeScheduledVideoDownload stub"))

    override def publishDownloadProgress(id: String, downloadedBytes: Long): IO[Unit] = {
      downloadProgressUpdates = downloadProgressUpdates :+ (id, downloadedBytes)
      IO.unit
    }

    override def subscribeToScheduledVideoDownloadUpdates(groupId: String): Stream[IO, ScheduledVideoDownload] =
      scheduledVideoDownloadUpdates

    override def subscribeToWorkerStatusUpdates(groupId: String): Stream[IO, WorkerStatusUpdate] = workerStatusUpdates
  }

  class StubSynchronizationService extends SynchronizationService[IO] {
    var syncCount = 0
    override val sync: IO[SynchronizationResult] = IO.delay {
      syncCount += 1
      SynchronizationResult(0, 0, 0, 0, 0, 0)
    }
  }

  class StubBatchVideoService extends BatchVideoService[IO] {
    override def fetchByVideoFileResourceId(fileResourceId: String): IO[Video] =
      IO.raiseError(new NotImplementedError("fetchByVideoFileResourceId stub"))

    override def incrementWatchTime(videoId: String, duration: FiniteDuration): IO[FiniteDuration] =
      IO.pure(duration)

    override def saveDownload(file: com.ruchij.core.daos.resource.models.FileResource): IO[Video] =
      insert(file.id, file.id)
    override def insert(videoMetadataKey: String, fileResourceKey: String): IO[Video] =
      IO.raiseError(new NotImplementedError("insert stub"))

    override def update(videoId: String, size: Long): IO[Video] =
      IO.raiseError(new NotImplementedError("update stub"))

    override def deleteById(videoId: String, deleteVideoFile: Boolean): IO[Video] =
      IO.raiseError(new NotImplementedError("deleteById stub"))
  }

  class StubVideoWatchHistoryService extends VideoWatchHistoryService[IO] {
    override def addWatchHistory(
      userId: String,
      videoId: String,
      timestamp: Instant,
      watchDuration: FiniteDuration
    ): IO[Unit] =
      IO.unit

    override def getWatchHistoryByUser(
      userId: String,
      pageSize: Int,
      pageNumber: Int
    ): IO[List[DetailedVideoWatchHistory]] =
      IO.pure(List.empty)
  }

  class StubWorkExecutor(
    result: (ScheduledVideoDownload, Stream[IO, Boolean]) => IO[Video] = (_, _) =>
      IO.raiseError(new NotImplementedError("execute stub"))
  ) extends WorkExecutor[IO] {
    @volatile var executedTasks: List[ScheduledVideoDownload] = List.empty

    override def execute(
      scheduledVideoDownload: ScheduledVideoDownload,
      worker: Worker,
      interrupt: Stream[IO, Boolean],
      retries: Int
    ): IO[Video] = {
      executedTasks = executedTasks :+ scheduledVideoDownload
      result(scheduledVideoDownload, interrupt)
    }
  }

  class StubVideoWatchMetricsSubscriber extends Subscriber[IO, VideoWatchMetric] {
    override type C[X] = X
    override def subscribe(groupId: String): Stream[IO, VideoWatchMetric] = Stream.empty
    override def commit[H[_]: Foldable: Functor](records: H[VideoWatchMetric]): IO[Unit] = IO.unit
    override def extractValue(ca: VideoWatchMetric): VideoWatchMetric = ca
  }

  class StubScanForVideosCommandSubscriber extends Subscriber[IO, ScanVideosCommand] {
    override type C[X] = X
    override def subscribe(groupId: String): Stream[IO, ScanVideosCommand] = Stream.empty
    override def commit[H[_]: Foldable: Functor](records: H[ScanVideosCommand]): IO[Unit] = IO.unit
    override def extractValue(ca: ScanVideosCommand): ScanVideosCommand = ca
  }

  class StubMessageDao extends MessageDao[IO] {
    var deletedBeforeCount: Int = 0

    override def insert(channel: String, payload: String, createdAt: Instant): IO[Int] = IO.pure(1)
    override def maxId(channel: String): IO[Long] = IO.pure(0L)
    override def findAfter(channel: String, afterId: Long): IO[List[(Long, String)]] = IO.pure(List.empty)
    override def deleteBefore(timestamp: Instant): IO[Int] = IO.delay {
      deletedBeforeCount += 1
      0
    }
  }

  class StubBatchDuplicateDetectionService extends BatchDuplicateDetectionService[IO] {
    override def detect: IO[Map[FiniteDuration, Set[Set[String]]]] = IO.pure(Map.empty)
    override def run: IO[Unit] = IO.unit
  }

  class StubWorkerDao extends WorkerDao[IO] {
    var workers: List[Worker] = List.empty
    var reservedWorkers: List[String] = List.empty
    var releasedWorkers: List[String] = List.empty
    var releasedByOwners: List[String] = List.empty
    var assignedTasks: List[(String, String)] = List.empty
    var statusUpdates: List[(String, WorkerStatus)] = List.empty
    var restoredWorkers: List[String] = List.empty
    var allStatusUpdates: List[WorkerStatus] = List.empty
    var cleanedUpWorkers: List[Worker] = List.empty
    var heartbeatUpdates: List[(String, Instant)] = List.empty
    var clearedDownloads: List[String] = List.empty

    override def insert(worker: Worker): IO[Int] = {
      workers = workers :+ worker
      IO.pure(1)
    }

    override val all: IO[Seq[Worker]] = IO.delay(workers)

    override val idleWorker: IO[Option[Worker]] =
      IO.delay(workers.find(_.status == WorkerStatus.Available))

    override def reserveWorker(workerId: String, owner: String, timestamp: Instant): IO[Option[Worker]] = {
      reservedWorkers = reservedWorkers :+ workerId
      IO.pure(workers.find(_.id == workerId))
    }

    override def releaseWorker(workerId: String, owner: String): IO[Option[Worker]] = {
      releasedWorkers = releasedWorkers :+ workerId
      releasedByOwners = releasedByOwners :+ owner
      IO.pure(workers.find(_.id == workerId))
    }

    override def assignTask(workerId: String, taskId: String, owner: String, timestamp: Instant): IO[Option[Worker]] = {
      assignedTasks = assignedTasks :+ (workerId, taskId)
      IO.pure(workers.find(_.id == workerId))
    }

    override def getById(workerId: String): IO[Option[Worker]] =
      IO.pure(workers.find(_.id == workerId))

    override def setStatus(workerId: String, status: WorkerStatus): IO[Int] = {
      statusUpdates = statusUpdates :+ (workerId, status)
      IO.pure(1)
    }

    override def restoreDeletedWorker(workerId: String): IO[Int] =
      IO.delay {
        restoredWorkers = restoredWorkers :+ workerId
        1
      }

    override def updateWorkerStatuses(status: WorkerStatus): IO[Seq[Worker]] = {
      allStatusUpdates = allStatusUpdates :+ status
      IO.pure(workers)
    }

    override def cleanUpStaleWorkers(threshold: Instant): IO[Seq[Worker]] = {
      cleanedUpWorkers = workers.filter(_.heartBeatAt.exists(_.isBefore(threshold)))
      IO.pure(cleanedUpWorkers)
    }

    override def updateHeartBeat(workerId: String, owner: String, timestamp: Instant): IO[Option[Worker]] = {
      heartbeatUpdates = heartbeatUpdates :+ (workerId, timestamp)
      IO.pure(workers.find(_.id == workerId))
    }

    override def clearScheduledVideoDownload(scheduledVideoDownloadId: String): IO[Int] = {
      clearedDownloads = clearedDownloads :+ scheduledVideoDownloadId
      IO.pure(1)
    }
  }

  def createWorkerConfiguration(
    maxConcurrentDownloads: Int = 2,
    startTime: LocalTime = java.time.LocalTime.of(0, 0),
    endTime: LocalTime = java.time.LocalTime.of(0, 0),
    owner: String = "test-owner"
  ): WorkerConfiguration = WorkerConfiguration(maxConcurrentDownloads, startTime, endTime, owner)

  def createTestVideo(id: String = "test-video-id"): Video = {
    val fileResource = FileResource(
      id = s"$id-file",
      createdAt = testTimestamp,
      path = s"/videos/$id.mp4",
      mediaType = MediaType.video.mp4,
      size = 1024L
    )
    val videoMetadata = VideoMetadata(
      url = Uri.unsafeFromString(s"https://example.com/video/$id"),
      id = id,
      videoSite = VideoSite.YTDownloaderSite("example"),
      title = s"Test Video $id",
      duration = 300.seconds,
      size = 1024L,
      thumbnail = fileResource
    )
    Video(videoMetadata, fileResource, testTimestamp, 0.seconds)
  }

  def createScheduledVideoDownload(
    id: String = "test-id",
    status: SchedulingStatus = SchedulingStatus.Queued
  ): ScheduledVideoDownload = {
    val fileResource = FileResource(
      id = s"$id-file",
      createdAt = testTimestamp,
      path = s"/images/$id.jpg",
      mediaType = MediaType.image.jpeg,
      size = 1024L
    )
    val videoMetadata = VideoMetadata(
      url = Uri.unsafeFromString(s"https://example.com/video/$id"),
      id = id,
      videoSite = VideoSite.YTDownloaderSite("example"),
      title = s"Test Video $id",
      duration = 300.seconds,
      size = 1024L,
      thumbnail = fileResource
    )
    ScheduledVideoDownload(
      scheduledAt = testTimestamp,
      lastUpdatedAt = testTimestamp,
      status = status,
      downloadedBytes = 0L,
      videoMetadata = videoMetadata,
      completedAt = None,
      errorInfo = None
    )
  }

  "isWorkPeriod" should "return true when start equals end (24/7 operation)" in runIO {
    val startTime = java.time.LocalTime.of(9, 0)
    val endTime = java.time.LocalTime.of(9, 0) // Same time means always working

    isWorkPeriodInUtc(startTime, endTime)(using Clock[IO]).map { result =>
      result mustBe true
    }
  }

  it should "return true when current time is within work period (same day)" in runIO {
    // Create a fixed clock at 14:00
    given clock: Clock[IO] = createFixedClock(14, 0)

    val startTime = java.time.LocalTime.of(9, 0)
    val endTime = java.time.LocalTime.of(18, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe true
    }
  }

  it should "return false when current time is outside work period (same day)" in runIO {
    // Create a fixed clock at 20:00 (8 PM)
    given clock: Clock[IO] = createFixedClock(20, 0)

    val startTime = java.time.LocalTime.of(9, 0)
    val endTime = java.time.LocalTime.of(18, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe false
    }
  }

  it should "return true when current time is within overnight work period" in runIO {
    // Create a fixed clock at 23:00 (11 PM) - should be within 22:00 to 6:00
    given clock: Clock[IO] = createFixedClock(23, 0)

    val startTime = java.time.LocalTime.of(22, 0)
    val endTime = java.time.LocalTime.of(6, 0) // Overnight period

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe true
    }
  }

  it should "return true when current time is in early morning of overnight work period" in runIO {
    // Create a fixed clock at 3:00 AM - should be within 22:00 to 6:00
    given clock: Clock[IO] = createFixedClock(3, 0)

    val startTime = java.time.LocalTime.of(22, 0)
    val endTime = java.time.LocalTime.of(6, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe true
    }
  }

  it should "return false when current time is outside overnight work period" in runIO {
    // Create a fixed clock at 12:00 noon - should be outside 22:00 to 6:00
    given clock: Clock[IO] = createFixedClock(12, 0)

    val startTime = java.time.LocalTime.of(22, 0)
    val endTime = java.time.LocalTime.of(6, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe false
    }
  }

  it should "handle edge case at exact start time" in runIO {
    // Create a fixed clock at exactly 9:00
    given clock: Clock[IO] = createFixedClock(9, 0)

    val startTime = java.time.LocalTime.of(9, 0)
    val endTime = java.time.LocalTime.of(18, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      // isAfter is exclusive, so exactly at start time should be false
      result mustBe false
    }
  }

  it should "handle edge case just after start time" in runIO {
    // Create a fixed clock at 9:01
    given clock: Clock[IO] = createFixedClock(9, 1)

    val startTime = java.time.LocalTime.of(9, 0)
    val endTime = java.time.LocalTime.of(18, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe true
    }
  }

  private def createFixedClock(hour: Int, minute: Int): Clock[IO] = new Clock[IO] {
    override val timestamp: IO[Instant] = IO.pure(TimeUtils.instantOf(2024, 1, 15, hour, minute))
  }

  // The fixed clocks above are built in UTC, so evaluate the work period in UTC too
  private def isWorkPeriodInUtc(start: LocalTime, end: LocalTime)(using clock: Clock[IO]): IO[Boolean] =
    SchedulerImpl.isWorkPeriod[IO](start, end, ZoneOffset.UTC)

  it should "evaluate the work period in the given time zone" in runIO {
    // 14:00 UTC on 15 Jan 2024 is 01:00 the next day in Sydney (UTC+11 during daylight saving)
    given clock: Clock[IO] = createFixedClock(14, 0)

    val startTime = LocalTime.of(9, 0)
    val endTime = LocalTime.of(18, 0)

    for {
      inUtc <- SchedulerImpl.isWorkPeriod[IO](startTime, endTime, ZoneOffset.UTC)
      inSydney <- SchedulerImpl.isWorkPeriod[IO](startTime, endTime, ZoneId.of("Australia/Sydney"))
    } yield {
      inUtc mustBe true
      inSydney mustBe false
    }
  }

  it should "use the system default time zone when none is given" in runIO {
    given clock: Clock[IO] = createFixedClock(14, 0)

    val localTime = TimeUtils.instantOf(2024, 1, 15, 14, 0).atZone(ZoneId.systemDefault()).toLocalTime
    for {
      around <- SchedulerImpl.isWorkPeriod[IO](localTime.minusHours(1), localTime.plusHours(1))
      away <- SchedulerImpl.isWorkPeriod[IO](localTime.plusHours(2), localTime.plusHours(4))
    } yield {
      around mustBe true
      away mustBe false
    }
  }

  "isWorkPeriod" should "handle end of day edge case" in runIO {
    given clock: Clock[IO] = createFixedClock(23, 59)

    val startTime = java.time.LocalTime.of(9, 0)
    val endTime = java.time.LocalTime.of(18, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe false
    }
  }

  it should "handle midnight edge case" in runIO {
    given clock: Clock[IO] = createFixedClock(0, 0)

    val startTime = java.time.LocalTime.of(22, 0)
    val endTime = java.time.LocalTime.of(6, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      // 00:00 is before 6:00, so it should be within the overnight period
      result mustBe true
    }
  }

  it should "handle exact end time for overnight period" in runIO {
    given clock: Clock[IO] = createFixedClock(6, 0)

    val startTime = java.time.LocalTime.of(22, 0)
    val endTime = java.time.LocalTime.of(6, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      // isBefore is exclusive, so exactly at end time should be false
      result mustBe false
    }
  }

  it should "handle just before end time" in runIO {
    given clock: Clock[IO] = createFixedClock(17, 59)

    val startTime = java.time.LocalTime.of(9, 0)
    val endTime = java.time.LocalTime.of(18, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe true
    }
  }

  // Identity transaction for testing (IO ~> IO)
  given identityTransaction: (IO ~> IO) = FunctionK.id[IO]

  // Default Clock for tests
  val defaultClock: Clock[IO] = Clock[IO]

  def createScheduler(
    workerDao: StubWorkerDao,
    workerConfiguration: WorkerConfiguration = createWorkerConfiguration(),
    maybeMessageTransaction: Option[IO ~> IO] = None,
    batchSchedulingService: StubBatchSchedulingService = new StubBatchSchedulingService(),
    workExecutor: StubWorkExecutor = new StubWorkExecutor(),
    synchronizationService: SynchronizationService[IO] = new StubSynchronizationService,
    batchVideoService: BatchVideoService[IO] = new StubBatchVideoService,
    videoWatchMetricsSubscriber: Subscriber[IO, VideoWatchMetric] = new StubVideoWatchMetricsSubscriber,
    scanForVideosCommandSubscriber: Subscriber[IO, ScanVideosCommand] = new StubScanForVideosCommandSubscriber,
    requestedWorkerStatus: IO[Option[WorkerStatus]] = IO.none
  )(using clock: Clock[IO]): SchedulerImpl[IO, IO] = {
    new SchedulerImpl[IO, IO](
      batchSchedulingService = batchSchedulingService,
      synchronizationService = synchronizationService,
      batchVideoService = batchVideoService,
      videoWatchHistoryService = new StubVideoWatchHistoryService,
      workExecutor = workExecutor,
      duplicateDetectionService = new StubBatchDuplicateDetectionService,
      videoWatchMetricsSubscriber = videoWatchMetricsSubscriber,
      scanForVideosCommandSubscriber = scanForVideosCommandSubscriber,
      passwordResetEmails = fs2.Stream.empty,
      requestedWorkerStatus = requestedWorkerStatus,
      workerDao = workerDao,
      messageDao = new StubMessageDao,
      maybeMessageTransaction = maybeMessageTransaction,
      workerConfiguration = workerConfiguration,
      instanceId = "test-instance"
    )
  }

  // SchedulerImpl.init tests
  "SchedulerImpl.init" should "create workers when none exist" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    val config = createWorkerConfiguration(maxConcurrentDownloads = 2)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      workerDao.workers.size mustBe 2
      workerDao.workers.map(_.id) must contain allOf ("worker-00", "worker-01")
      workerDao.workers.forall(_.status == WorkerStatus.Available) mustBe true
    }
  }

  it should "create correct number of workers based on configuration" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    val config = createWorkerConfiguration(maxConcurrentDownloads = 5)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      workerDao.workers.size mustBe 5
      workerDao.workers.map(_.id).toSet mustBe Set("worker-00", "worker-01", "worker-02", "worker-03", "worker-04")
    }
  }

  it should "not create duplicate workers if they already exist" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    // Pre-populate with existing workers
    workerDao.workers = List(
      Worker("worker-00", WorkerStatus.Available, None, None, None, None),
      Worker("worker-01", WorkerStatus.Available, None, None, None, None)
    )
    val config = createWorkerConfiguration(maxConcurrentDownloads = 2)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      // Should still have exactly 2 workers (no duplicates created)
      workerDao.workers.size mustBe 2
    }
  }

  it should "mark extra workers as Deleted when reducing maxConcurrentDownloads" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    // Pre-populate with 4 workers
    workerDao.workers = List(
      Worker("worker-00", WorkerStatus.Available, None, None, None, None),
      Worker("worker-01", WorkerStatus.Available, None, None, None, None),
      Worker("worker-02", WorkerStatus.Available, None, None, None, None),
      Worker("worker-03", WorkerStatus.Available, None, None, None, None)
    )
    val config = createWorkerConfiguration(maxConcurrentDownloads = 2)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      // Workers 02 and 03 should be marked as Deleted
      val deletedWorkers = workerDao.statusUpdates.filter(_._2 == WorkerStatus.Deleted)
      deletedWorkers.map(_._1).toSet mustBe Set("worker-02", "worker-03")
    }
  }

  it should "restore only the deleted workers that are needed again when increasing maxConcurrentDownloads" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    workerDao.workers = List(
      Worker("worker-00", WorkerStatus.Available, None, None, None, None),
      Worker("worker-01", WorkerStatus.Paused, None, None, None, None),
      Worker("worker-02", WorkerStatus.Deleted, None, None, None, None),
      Worker("worker-03", WorkerStatus.Deleted, None, None, None, None)
    )

    createScheduler(workerDao, createWorkerConfiguration(maxConcurrentDownloads = 3)).init.map { _ =>
      workerDao.restoredWorkers mustBe List("worker-02")
      workerDao.statusUpdates mustBe empty
      workerDao.workers.size mustBe 4
    }
  }

  it should "create new workers when increasing maxConcurrentDownloads" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    // Pre-populate with 2 workers
    workerDao.workers = List(
      Worker("worker-00", WorkerStatus.Available, None, None, None, None),
      Worker("worker-01", WorkerStatus.Available, None, None, None, None)
    )
    val config = createWorkerConfiguration(maxConcurrentDownloads = 4)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      // Should now have 4 workers total
      workerDao.workers.size mustBe 4
      workerDao.workers.map(_.id).toSet mustBe Set("worker-00", "worker-01", "worker-02", "worker-03")
    }
  }

  it should "handle zero maxConcurrentDownloads" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    val config = createWorkerConfiguration(maxConcurrentDownloads = 0)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      workerDao.workers.size mustBe 0
    }
  }

  it should "not delete workers already marked as Deleted" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    // Pre-populate with workers, some already deleted
    workerDao.workers = List(
      Worker("worker-00", WorkerStatus.Available, None, None, None, None),
      Worker("worker-01", WorkerStatus.Available, None, None, None, None),
      Worker("worker-02", WorkerStatus.Deleted, None, None, None, None),
      Worker("worker-03", WorkerStatus.Available, None, None, None, None)
    )
    val config = createWorkerConfiguration(maxConcurrentDownloads = 2)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      // worker-02 is already deleted, only worker-03 should be marked as deleted
      val deletedWorkers = workerDao.statusUpdates.filter(_._2 == WorkerStatus.Deleted)
      deletedWorkers.map(_._1).toSet mustBe Set("worker-03")
    }
  }

  it should "handle workers with Paused status when reducing count" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    workerDao.workers = List(
      Worker("worker-00", WorkerStatus.Available, None, None, None, None),
      Worker("worker-01", WorkerStatus.Paused, None, None, None, None),
      Worker("worker-02", WorkerStatus.Available, None, None, None, None)
    )
    val config = createWorkerConfiguration(maxConcurrentDownloads = 1)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      // worker-01 and worker-02 should be marked as deleted
      val deletedWorkers = workerDao.statusUpdates.filter(_._2 == WorkerStatus.Deleted)
      deletedWorkers.map(_._1).toSet mustBe Set("worker-01", "worker-02")
    }
  }

  it should "handle single worker configuration" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    val config = createWorkerConfiguration(maxConcurrentDownloads = 1)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      workerDao.workers.size mustBe 1
      workerDao.workers.head.id mustBe "worker-00"
    }
  }

  it should "handle large maxConcurrentDownloads" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    val config = createWorkerConfiguration(maxConcurrentDownloads = 10)
    val scheduler = createScheduler(workerDao, config)

    scheduler.init.map { _ =>
      workerDao.workers.size mustBe 10
      workerDao.workers.map(_.id).toSet mustBe Range(0, 10).map(Worker.workerIdFromIndex).toSet
    }
  }

  it should "apply a worker pause that was requested while batch was not running" in runIO {
    given clock: Clock[IO] = defaultClock
    val workerDao = new StubWorkerDao
    val batchSchedulingService = new StubBatchSchedulingService()

    createScheduler(
      workerDao,
      batchSchedulingService = batchSchedulingService,
      requestedWorkerStatus = IO.pure(Some(WorkerStatus.Paused))
    ).init.map { _ =>
      // The workers are created first, so that they are paused too
      workerDao.workers.size mustBe 2
      workerDao.allStatusUpdates mustBe List(WorkerStatus.Paused)
      batchSchedulingService.bulkStatusUpdates mustBe List((SchedulingStatus.Active, SchedulingStatus.WorkersPaused))
    }
  }

  it should "leave the workers as they are when the requested worker status is not set or cannot be fetched" in runIO {
    given clock: Clock[IO] = defaultClock

    List[IO[Option[WorkerStatus]]](IO.none, IO.raiseError(new RuntimeException("Redis is down"))).traverse_ {
      requestedWorkerStatus =>
        val workerDao = new StubWorkerDao

        createScheduler(workerDao, requestedWorkerStatus = requestedWorkerStatus).init.map { _ =>
          workerDao.workers.size mustBe 2
          workerDao.allStatusUpdates mustBe empty
        }
    }
  }

  // Test StubWorkerDao cleanUpStaleWorkers
  "isWorkPeriod" should "handle work period spanning midnight start" in runIO {
    given clock: Clock[IO] = createFixedClock(22, 30)

    val startTime = java.time.LocalTime.of(22, 0)
    val endTime = java.time.LocalTime.of(6, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe true
    }
  }

  it should "handle just after midnight in overnight period" in runIO {
    given clock: Clock[IO] = createFixedClock(0, 30)

    val startTime = java.time.LocalTime.of(22, 0)
    val endTime = java.time.LocalTime.of(6, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe true
    }
  }

  it should "handle middle of day outside overnight period" in runIO {
    given clock: Clock[IO] = createFixedClock(15, 0)

    val startTime = java.time.LocalTime.of(22, 0)
    val endTime = java.time.LocalTime.of(6, 0)

    isWorkPeriodInUtc(startTime, endTime).map { result =>
      result mustBe false
    }
  }

  private def availableWorker(id: String = "worker-00"): Worker =
    Worker(id, WorkerStatus.Available, None, None, None, None)

  "SchedulerImpl.run" should "assign a queued task to an idle worker and emit the downloaded video" in runIO {
    given clock: Clock[IO] = defaultClock

    val task = createScheduledVideoDownload("queued-task")
    val video = createTestVideo("queued-task")

    val workerDao = new StubWorkerDao
    workerDao.workers = List(availableWorker())

    val batchSchedulingService = new StubBatchSchedulingService()
    batchSchedulingService.acquiredTasks = List(task)

    val workExecutor = new StubWorkExecutor((_, _) => IO.pure(video))

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = workExecutor
      )

    TestControl.executeEmbed(scheduler.run.head.compile.lastOrError.timeout(15.seconds)).map { downloaded =>
      downloaded mustBe video
      workerDao.reservedWorkers must contain("worker-00")
      workerDao.assignedTasks must contain(("worker-00", task.videoMetadata.id))
      workerDao.releasedWorkers must contain("worker-00")
      // The worker is only released if this instance still owns it
      workerDao.releasedByOwners.distinct mustBe List("test-owner")
      batchSchedulingService.publishedIds must contain(task.videoMetadata.id)
      workExecutor.executedTasks mustBe List(task)
    }
  }

  it should "record an error against the task and release the worker when the executor fails" in runIO {
    given clock: Clock[IO] = defaultClock

    val task = createScheduledVideoDownload("failing-task")
    val failure = new RuntimeException("Download failed")

    val workerDao = new StubWorkerDao
    workerDao.workers = List(availableWorker())

    val batchSchedulingService = new StubBatchSchedulingService()
    batchSchedulingService.acquiredTasks = List(task)

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = new StubWorkExecutor((_, _) => IO.raiseError(failure))
      )

    TestControl.executeEmbed(scheduler.run.interruptAfter(3.seconds).compile.toList).map { downloaded =>
      downloaded mustBe empty
      batchSchedulingService.erroredTasks.map { case (id, _) => id } must contain(task.videoMetadata.id)
      batchSchedulingService.erroredTasks.map { case (_, throwable) => throwable } must contain(failure)
      workerDao.releasedWorkers must contain("worker-00")
    }
  }

  it should "pause the active download and the workers when a worker pause update arrives" in runIO {
    given clock: Clock[IO] = defaultClock

    val task = createScheduledVideoDownload("paused-task")

    val workerDao = new StubWorkerDao
    workerDao.workers = List(availableWorker())

    val batchSchedulingService =
      new StubBatchSchedulingService(workerStatusUpdates =
        Stream.awakeEvery[IO](500.millis).as(WorkerStatusUpdate(WorkerStatus.Paused))
      )
    batchSchedulingService.acquiredTasks = List(task)

    // Behaves like WorkExecutorImpl: the first pause signal abandons the download
    val workExecutor =
      new StubWorkExecutor((_, interrupt) => interrupt.head.compile.drain.productR(IO.raiseError(PausedVideoDownload)))

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = workExecutor
      )

    TestControl.executeEmbed(scheduler.run.interruptAfter(4.seconds).compile.toList).map { downloaded =>
      downloaded mustBe empty
      workExecutor.executedTasks must contain(task)
      batchSchedulingService.erroredTasks mustBe empty
      batchSchedulingService.bulkStatusUpdates must contain((SchedulingStatus.Active, SchedulingStatus.WorkersPaused))
      workerDao.allStatusUpdates must contain(WorkerStatus.Paused)
      workerDao.releasedWorkers must contain("worker-00")
    }
  }

  it should "still emit the downloaded video when another instance has taken over the worker" in runIO {
    given clock: Clock[IO] = defaultClock

    val task = createScheduledVideoDownload("taken-over-task")
    val video = createTestVideo("taken-over-task")

    // The worker was freed as stale and claimed by another instance, so it is no longer released by this instance
    val workerDao = new StubWorkerDao {
      override def releaseWorker(workerId: String, owner: String): IO[Option[Worker]] =
        super.releaseWorker(workerId, owner).as(None)
    }
    workerDao.workers = List(availableWorker())

    val batchSchedulingService = new StubBatchSchedulingService()
    batchSchedulingService.acquiredTasks = List(task)

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = new StubWorkExecutor((_, _) => IO.pure(video))
      )

    TestControl.executeEmbed(scheduler.run.head.interruptAfter(30.seconds).compile.toList).map { downloaded =>
      downloaded mustBe List(video)
    }
  }

  private val transientFailure = new RuntimeException("Connection to the database was lost")

  /** Fails the first `failures` evaluations of `success`, then succeeds. */
  private class FlakyCall(failures: Int) {
    @volatile var calls: Int = 0

    def apply[A](success: => IO[A]): IO[A] =
      IO.defer {
        calls += 1
        if (calls <= failures) IO.raiseError(transientFailure) else success
      }
  }

  "SchedulerImpl.run" should "keep cleaning up stale workers and timed out downloads after a failure" in runIO {
    given clock: Clock[IO] = defaultClock

    val flakyCleanUp = new FlakyCall(failures = 1)
    val flakyTimedOutTasks = new FlakyCall(failures = 1)

    val workerDao = new StubWorkerDao {
      override def cleanUpStaleWorkers(threshold: Instant): IO[Seq[Worker]] =
        flakyCleanUp(super.cleanUpStaleWorkers(threshold))
    }

    val batchSchedulingService = new StubBatchSchedulingService() {
      override def updateTimedOutTasks(timeout: FiniteDuration): IO[Seq[ScheduledVideoDownload]] =
        flakyTimedOutTasks(super.updateTimedOutTasks(timeout))
    }

    val scheduler = createScheduler(workerDao, batchSchedulingService = batchSchedulingService)

    TestControl.executeEmbed(scheduler.run.interruptAfter(3.minutes).compile.drain.attempt).map { result =>
      result mustBe Right((): Unit)

      // Both tasks run every 30 seconds, so they keep running on the following ticks after the first one fails
      flakyCleanUp.calls must be >= 5
      flakyTimedOutTasks.calls must be >= 5
    }
  }

  it should "keep handling scan commands and worker status updates after they fail" in runIO {
    given clock: Clock[IO] = defaultClock

    val flakySync = new FlakyCall(failures = 1)
    val flakyWorkerStatuses = new FlakyCall(failures = 1)

    val synchronizationService = new StubSynchronizationService {
      override val sync: IO[SynchronizationResult] = flakySync(IO.pure(SynchronizationResult.Zero))
    }

    val workerDao = new StubWorkerDao {
      override def updateWorkerStatuses(status: WorkerStatus): IO[Seq[Worker]] =
        flakyWorkerStatuses(super.updateWorkerStatuses(status))
    }

    val scanCommands = Stream.awakeEvery[IO](10.seconds).take(2).as(ScanVideosCommand(testTimestamp))

    val batchSchedulingService =
      new StubBatchSchedulingService(workerStatusUpdates =
        Stream.awakeEvery[IO](10.seconds).take(2).as(WorkerStatusUpdate(WorkerStatus.Available))
      )

    val scheduler =
      createScheduler(
        workerDao,
        batchSchedulingService = batchSchedulingService,
        synchronizationService = synchronizationService,
        scanForVideosCommandSubscriber = new StubScanForVideosCommandSubscriber {
          override def subscribe(groupId: String): Stream[IO, ScanVideosCommand] = scanCommands
        }
      )

    TestControl.executeEmbed(scheduler.run.interruptAfter(1.minute).compile.drain.attempt).map { result =>
      result mustBe Right((): Unit)
      flakySync.calls mustBe 2
      flakyWorkerStatuses.calls mustBe 2
    }
  }

  private def videoWatchMetric(videoFileResourceId: String): VideoWatchMetric =
    VideoWatchMetric("user-id", videoFileResourceId, 0, 512, testTimestamp)

  private class RecordingVideoWatchMetricsSubscriber(records: List[VideoWatchMetric])
      extends StubVideoWatchMetricsSubscriber {
    @volatile var committed: List[VideoWatchMetric] = List.empty

    override def subscribe(groupId: String): Stream[IO, VideoWatchMetric] = Stream.emits(records) ++ Stream.never[IO]

    override def commit[H[_]: Foldable: Functor](records: H[VideoWatchMetric]): IO[Unit] =
      IO.delay { committed = committed ++ Foldable[H].toList(records) }
  }

  private class RecordingBatchVideoService(fetch: String => IO[Video]) extends StubBatchVideoService {
    @volatile var fetchAttempts: Map[String, Int] = Map.empty
    @volatile var watchTimeIncrements: List[String] = List.empty

    override def fetchByVideoFileResourceId(fileResourceId: String): IO[Video] =
      IO.delay {
        fetchAttempts = fetchAttempts.updated(fileResourceId, fetchAttempts.getOrElse(fileResourceId, 0) + 1)
      }.productR(fetch(fileResourceId))

    override def incrementWatchTime(videoId: String, duration: FiniteDuration): IO[FiniteDuration] =
      IO.delay { watchTimeIncrements = watchTimeIncrements :+ videoId }.as(duration)
  }

  it should "retry a video watch metric that fails transiently before committing it" in runIO {
    given clock: Clock[IO] = defaultClock

    val video = createTestVideo("watched-video")
    val fetchVideo = new FlakyCall(failures = 2)

    val batchVideoService = new RecordingBatchVideoService(_ => fetchVideo(IO.pure(video)))

    val metric = videoWatchMetric(video.fileResource.id)
    val subscriber = new RecordingVideoWatchMetricsSubscriber(List(metric))

    val scheduler =
      createScheduler(
        new StubWorkerDao,
        batchVideoService = batchVideoService,
        videoWatchMetricsSubscriber = subscriber
      )

    TestControl.executeEmbed(scheduler.run.interruptAfter(2.minutes).compile.drain).map { _ =>
      fetchVideo.calls mustBe 3
      batchVideoService.watchTimeIncrements mustBe List(video.videoMetadata.id)
      subscriber.committed mustBe List(metric)
    }
  }

  it should "skip a video watch metric that keeps failing so that the later metrics are still processed" in runIO {
    given clock: Clock[IO] = defaultClock

    val video = createTestVideo("watched-video")

    val batchVideoService =
      new RecordingBatchVideoService({
        case "poison-file" => IO.raiseError(new IllegalStateException("Unable to process the metric"))
        case "deleted-file" => IO.raiseError(ResourceNotFoundException("Video file not found"))
        case _ => IO.pure(video)
      })

    val metrics = List(videoWatchMetric("poison-file"), videoWatchMetric("deleted-file"), videoWatchMetric("ok-file"))
    val subscriber = new RecordingVideoWatchMetricsSubscriber(metrics)

    val scheduler =
      createScheduler(
        new StubWorkerDao,
        batchVideoService = batchVideoService,
        videoWatchMetricsSubscriber = subscriber
      )

    TestControl.executeEmbed(scheduler.run.interruptAfter(2.minutes).compile.drain.attempt).map { result =>
      result mustBe Right((): Unit)

      // A failure that may be transient is retried a bounded number of times, a missing video is not retried
      batchVideoService.fetchAttempts mustBe Map("poison-file" -> 4, "deleted-file" -> 1, "ok-file" -> 1)
      batchVideoService.watchTimeIncrements mustBe List(video.videoMetadata.id)
      subscriber.committed mustBe metrics
    }
  }

  private val OwnedStatuses: Set[SchedulingStatus] =
    Set(SchedulingStatus.Acquired, SchedulingStatus.Active, SchedulingStatus.Downloaded)

  private val ClaimedStatuses: Set[SchedulingStatus] = Set(SchedulingStatus.Acquired, SchedulingStatus.Active)

  "SchedulerImpl.run" should "re-queue a cancelled download only if its worker still owns it" in runIO {
    given clock: Clock[IO] = defaultClock

    val task = createScheduledVideoDownload("cancelled-task")

    val workerDao = new StubWorkerDao
    workerDao.workers = List(availableWorker())

    val batchSchedulingService = new StubBatchSchedulingService()
    batchSchedulingService.acquiredTasks = List(task)

    // The download is still running when the batch application shuts down
    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = new StubWorkExecutor((_, _) => IO.never)
      )

    TestControl.executeEmbed(scheduler.run.interruptAfter(5.seconds).compile.drain).map { _ =>
      // A download that was completed or paused in the meantime must not be put back in the queue
      batchSchedulingService.statusUpdates mustBe empty
      batchSchedulingService.guardedStatusUpdates mustBe
        List((task.videoMetadata.id, OwnedStatuses, SchedulingStatus.Queued))
      workerDao.releasedWorkers must contain("worker-00")
    }
  }

  it should "shut down cleanly when a cancelled download has been deleted" in runIO {
    given clock: Clock[IO] = defaultClock

    val task = createScheduledVideoDownload("deleted-task")

    val workerDao = new StubWorkerDao
    workerDao.workers = List(availableWorker())

    val batchSchedulingService = new StubBatchSchedulingService() {
      override def transitionSchedulingStatusById(
        id: String,
        from: Set[SchedulingStatus],
        to: SchedulingStatus
      ): IO[Option[ScheduledVideoDownload]] =
        super.transitionSchedulingStatusById(id, from, to).as(None)
    }
    batchSchedulingService.acquiredTasks = List(task)

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = new StubWorkExecutor((_, _) => IO.never)
      )

    TestControl.executeEmbed(scheduler.run.interruptAfter(5.seconds).compile.drain.attempt).map { result =>
      result mustBe Right((): Unit)
      batchSchedulingService.guardedStatusUpdates.map(_._1) mustBe List(task.videoMetadata.id)
      workerDao.releasedWorkers must contain("worker-00")
    }
  }

  it should "put a task back as WorkersPaused when the workers are paused while it is being assigned" in runIO {
    given clock: Clock[IO] = defaultClock

    val task = createScheduledVideoDownload("paused-during-claim")

    // The workers were paused between reserving the worker and assigning the task to it, which removed its owner
    val workerDao = new StubWorkerDao {
      override def assignTask(workerId: String, taskId: String, owner: String, timestamp: Instant): IO[Option[Worker]] =
        IO.delay {
          workers = workers.map(_.copy(status = WorkerStatus.Paused, owner = None))
        } *> IO.raiseError(new IllegalStateException("Expected a single row to be updated, but 0 rows were updated"))
    }
    workerDao.workers = List(availableWorker())

    val batchSchedulingService = new StubBatchSchedulingService()
    batchSchedulingService.acquiredTasks = List(task)

    val workExecutor = new StubWorkExecutor((_, _) => IO.never)

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = workExecutor
      )

    TestControl.executeEmbed(scheduler.run.interruptAfter(1500.millis).compile.drain).map { _ =>
      workExecutor.executedTasks mustBe empty
      batchSchedulingService.guardedStatusUpdates must contain(
        (task.videoMetadata.id, ClaimedStatuses, SchedulingStatus.WorkersPaused)
      )
    }
  }

  it should "put a task back in the queue when it cannot be published after it was assigned" in runIO {
    given clock: Clock[IO] = defaultClock

    val task = createScheduledVideoDownload("unpublished-task")

    val workerDao = new StubWorkerDao
    workerDao.workers = List(availableWorker())

    val batchSchedulingService = new StubBatchSchedulingService() {
      override def publishScheduledVideoDownload(id: String): IO[ScheduledVideoDownload] =
        IO.raiseError(new RuntimeException("Kafka is unavailable"))
    }
    batchSchedulingService.acquiredTasks = List(task)

    val workExecutor = new StubWorkExecutor((_, _) => IO.never)

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = workExecutor
      )

    TestControl.executeEmbed(scheduler.run.interruptAfter(1500.millis).compile.drain).map { _ =>
      workExecutor.executedTasks mustBe empty
      batchSchedulingService.guardedStatusUpdates must contain(
        (task.videoMetadata.id, ClaimedStatuses, SchedulingStatus.Queued)
      )
      workerDao.releasedWorkers must contain("worker-00")
    }
  }

  it should "resubscribe to the scheduled video download and worker status updates with the same group ids" in runIO {
    given clock: Clock[IO] = defaultClock

    class FailingSubscriptions extends StubBatchSchedulingService() {
      @volatile var scheduledVideoDownloadGroupIds: List[String] = List.empty
      @volatile var workerStatusGroupIds: List[String] = List.empty

      override def subscribeToScheduledVideoDownloadUpdates(groupId: String): Stream[IO, ScheduledVideoDownload] =
        // Records every time the subscription starts, as a restart runs the same stream again
        Stream.exec(IO.delay { scheduledVideoDownloadGroupIds = scheduledVideoDownloadGroupIds :+ groupId }) ++
          Stream.raiseError[IO](new RuntimeException("Consumer failed"))

      override def subscribeToWorkerStatusUpdates(groupId: String): Stream[IO, WorkerStatusUpdate] =
        // Records every time the subscription starts, as a restart runs the same stream again
        Stream.exec(IO.delay { workerStatusGroupIds = workerStatusGroupIds :+ groupId }) ++
          Stream.raiseError[IO](new RuntimeException("Consumer failed"))
    }

    val batchSchedulingService = new FailingSubscriptions
    val scheduler = createScheduler(new StubWorkerDao, batchSchedulingService = batchSchedulingService)

    TestControl.executeEmbed(scheduler.run.interruptAfter(25.seconds).compile.drain).map { _ =>
      // The committed offsets of a consumer group only apply to a consumer that rejoins with the same group id
      batchSchedulingService.scheduledVideoDownloadGroupIds.size must be >= 2
      batchSchedulingService.scheduledVideoDownloadGroupIds.distinct mustBe List("batch-scheduler-test-instance")
      batchSchedulingService.workerStatusGroupIds.size must be >= 2
      batchSchedulingService.workerStatusGroupIds.distinct mustBe List("batch-scheduler-test-instance")
    }
  }

  // Clock[IO] reads the wall clock, which barely moves while TestControl runs virtual time. Updates sent after a task
  // started could then carry the same timestamp as the task, so these tests use a clock that follows virtual time.
  private val virtualClock: Clock[IO] = new Clock[IO] {
    override val timestamp: IO[Instant] = IO.realTime.map(duration => Instant.ofEpochMilli(duration.toMillis))
  }

  /** Behaves like WorkExecutorImpl: completes the download after 10 seconds, unless it is interrupted first. */
  private class InterruptibleWorkExecutor(video: Video) extends StubWorkExecutor() {
    @volatile var interrupted: Boolean = false

    override def execute(
      scheduledVideoDownload: ScheduledVideoDownload,
      worker: Worker,
      interrupt: Stream[IO, Boolean],
      retries: Int
    ): IO[Video] = {
      executedTasks = executedTasks :+ scheduledVideoDownload

      IO.race(interrupt.head.compile.drain, IO.sleep(10.seconds)).flatMap {
        case Left(_) => IO.delay { interrupted = true }.productR(IO.raiseError(PausedVideoDownload))
        case Right(_) => IO.pure(video)
      }
    }
  }

  private val interruptibleTask = createScheduledVideoDownload("interruptible-task")

  /** Repeats the update every 500ms, so that it also reaches subscribers that join the topic later. */
  private def repeatedUpdates(update: Instant => ScheduledVideoDownload): Stream[IO, ScheduledVideoDownload] =
    Stream.awakeEvery[IO](500.millis).evalMap(_ => virtualClock.timestamp.map(update))

  private def interruptibleScheduler(
    updates: Stream[IO, ScheduledVideoDownload]
  ): (SchedulerImpl[IO, IO], StubBatchSchedulingService, StubWorkerDao, InterruptibleWorkExecutor) = {
    val workerDao = new StubWorkerDao
    workerDao.workers = List(availableWorker())

    val batchSchedulingService = new StubBatchSchedulingService(scheduledVideoDownloadUpdates = updates)
    batchSchedulingService.acquiredTasks = List(interruptibleTask)

    val workExecutor = new InterruptibleWorkExecutor(createTestVideo(interruptibleTask.videoMetadata.id))

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = workExecutor
      )(using virtualClock)

    (scheduler, batchSchedulingService, workerDao, workExecutor)
  }

  List(
    SchedulingStatus.Error,
    SchedulingStatus.WorkersPaused,
    SchedulingStatus.Stale,
    SchedulingStatus.Paused,
    SchedulingStatus.Deleted
  ).foreach { status =>
    "SchedulerImpl.run" should s"interrupt the active download when it is updated to $status" in runIO {
      val (scheduler, batchSchedulingService, workerDao, workExecutor) =
        interruptibleScheduler {
          repeatedUpdates(timestamp => interruptibleTask.copy(status = status, lastUpdatedAt = timestamp))
        }

      TestControl.executeEmbed(scheduler.run.interruptAfter(5.seconds).compile.toList).map { downloaded =>
        downloaded mustBe empty
        workExecutor.executedTasks must contain(interruptibleTask)
        workExecutor.interrupted mustBe true
        // An interrupted download is not a failure
        batchSchedulingService.erroredTasks mustBe empty
        workerDao.releasedWorkers must contain("worker-00")
      }
    }
  }

  List[(String, Instant => ScheduledVideoDownload)](
    "is for another video" ->
      (timestamp =>
        createScheduledVideoDownload("other-task", SchedulingStatus.Paused).copy(lastUpdatedAt = timestamp)
      ),
    "is a progress update" ->
      (timestamp => interruptibleTask.copy(status = SchedulingStatus.Active, lastUpdatedAt = timestamp)),
    // e.g. a message that is replayed after the download was resumed
    "was made before the download started" ->
      (_ => interruptibleTask.copy(status = SchedulingStatus.Paused, lastUpdatedAt = Instant.EPOCH))
  ).foreach { case (description, update) =>
    "SchedulerImpl.run" should s"not interrupt the active download for an update that $description" in runIO {
      val (scheduler, _, _, workExecutor) = interruptibleScheduler(repeatedUpdates(update))

      TestControl.executeEmbed(scheduler.run.head.compile.lastOrError.timeout(30.seconds)).map { downloaded =>
        downloaded.videoMetadata.id mustBe interruptibleTask.videoMetadata.id
        workExecutor.interrupted mustBe false
      }
    }
  }

  /** Sends the updates once, after the scheduler's subscribers have joined the topic. */
  private def updatesOnce(updates: ScheduledVideoDownload*): Stream[IO, ScheduledVideoDownload] =
    Stream.sleep_[IO](1.second) ++ Stream.emits(updates) ++ Stream.never[IO]

  "SchedulerImpl.run" should "delete the scheduled video downloads that are updated to Deleted" in runIO {
    given clock: Clock[IO] = defaultClock

    val batchSchedulingService =
      new StubBatchSchedulingService(scheduledVideoDownloadUpdates =
        updatesOnce(
          createScheduledVideoDownload("deleted-1", SchedulingStatus.Deleted),
          createScheduledVideoDownload("active", SchedulingStatus.Active),
          createScheduledVideoDownload("paused", SchedulingStatus.Paused),
          createScheduledVideoDownload("deleted-2", SchedulingStatus.Deleted)
        )
      ) {
        override def deleteById(id: String): IO[Option[ScheduledVideoDownload]] =
          super.deleteById(id).handleError(_ => Some(createScheduledVideoDownload(id, SchedulingStatus.Deleted)))
      }

    val scheduler = createScheduler(new StubWorkerDao, batchSchedulingService = batchSchedulingService)

    TestControl.executeEmbed(scheduler.run.interruptAfter(3.seconds).compile.drain).map { _ =>
      batchSchedulingService.deletedIds mustBe List("deleted-1", "deleted-2")
    }
  }

  it should "keep deleting scheduled video downloads after a deletion fails" in runIO {
    given clock: Clock[IO] = defaultClock

    // The stub fails every deletion
    val batchSchedulingService =
      new StubBatchSchedulingService(scheduledVideoDownloadUpdates =
        updatesOnce(
          createScheduledVideoDownload("failing-deletion", SchedulingStatus.Deleted),
          createScheduledVideoDownload("next-deletion", SchedulingStatus.Deleted)
        )
      )

    val scheduler = createScheduler(new StubWorkerDao, batchSchedulingService = batchSchedulingService)

    TestControl.executeEmbed(scheduler.run.interruptAfter(3.seconds).compile.drain).map { _ =>
      batchSchedulingService.deletedIds mustBe List("failing-deletion", "next-deletion")
    }
  }

  // The subscriptions stay open, as in production. The scheduler's topics are closed when a subscription ends.

  /** Downloads for longer than it takes to check for missed messages, unless it is interrupted */
  private def longDownload(video: Video): StubWorkExecutor =
    new StubWorkExecutor((_, interrupt) =>
      IO.race(interrupt.head.compile.drain, IO.sleep(10.minutes)).flatMap {
        case Left(_) => IO.raiseError(PausedVideoDownload)
        case Right(_) => IO.pure(video)
      }
    )

  it should "interrupt and delete a download whose deletion message was missed" in runIO {
    val batchSchedulingService = new StubBatchSchedulingService(Stream.never[IO], Stream.never[IO]) {
      override val pendingDeletions: IO[Seq[ScheduledVideoDownload]] =
        virtualClock.timestamp.map { timestamp =>
          if (deletedIds.isEmpty)
            Seq(interruptibleTask.copy(status = SchedulingStatus.Deleted, lastUpdatedAt = timestamp))
          else Seq.empty
        }
    }
    batchSchedulingService.acquiredTasks = List(interruptibleTask)

    val workerDao = new StubWorkerDao
    workerDao.workers = List(availableWorker())

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = longDownload(createTestVideo(interruptibleTask.videoMetadata.id))
      )(using virtualClock)

    TestControl.executeEmbed(scheduler.run.interruptAfter(70.seconds).compile.toList).map { downloaded =>
      downloaded mustBe empty
      batchSchedulingService.deletedIds mustBe List(interruptibleTask.videoMetadata.id)
      workerDao.releasedWorkers must contain("worker-00")
      batchSchedulingService.erroredTasks mustBe empty
    }
  }

  it should "pause the active download and the workers when the pause message was missed" in runIO {
    val batchSchedulingService = new StubBatchSchedulingService(Stream.never[IO], Stream.never[IO])
    batchSchedulingService.acquiredTasks = List(interruptibleTask)

    val workerDao = new StubWorkerDao
    workerDao.workers = List(availableWorker())

    // The first check fails, which must not stop the later ones
    val flakyWorkerStatus = new FlakyCall(failures = 1)

    val scheduler =
      createScheduler(
        workerDao,
        createWorkerConfiguration(maxConcurrentDownloads = 1),
        batchSchedulingService = batchSchedulingService,
        workExecutor = longDownload(createTestVideo(interruptibleTask.videoMetadata.id)),
        requestedWorkerStatus = flakyWorkerStatus(IO.pure(Some(WorkerStatus.Paused)))
      )(using virtualClock)

    TestControl.executeEmbed(scheduler.run.interruptAfter(70.seconds).compile.toList).map { downloaded =>
      downloaded mustBe empty
      workerDao.allStatusUpdates mustBe List(WorkerStatus.Paused)
      workerDao.releasedWorkers must contain("worker-00")
      batchSchedulingService.bulkStatusUpdates mustBe List((SchedulingStatus.Active, SchedulingStatus.WorkersPaused))
      batchSchedulingService.erroredTasks mustBe empty
    }
  }
}
