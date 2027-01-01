package com.ruchij.api.services.background

import cats.{Foldable, Functor}
import cats.effect.testkit.TestControl
import cats.effect.{Deferred, IO}
import com.ruchij.api.services.health.models.messaging.HealthCheckMessage
import com.ruchij.api.services.scheduling.ApiSchedulingService
import com.ruchij.api.services.scheduling.models.{ScheduledVideoDeletion, ScheduledVideoResult}
import com.ruchij.core.daos.resource.models.FileResource
import com.ruchij.core.daos.scheduling.models.{RangeValue, ScheduledVideoDownload, SchedulingStatus}
import com.ruchij.core.daos.videometadata.models.{VideoMetadata, VideoSite}
import com.ruchij.core.daos.workers.models.WorkerStatus
import com.ruchij.core.messaging.Subscriber
import com.ruchij.core.services.scheduling.models.DownloadProgress
import com.ruchij.core.test.IOSupport.runIO
import fs2.Stream
import fs2.concurrent.Topic
import org.http4s.MediaType
import org.http4s.implicits.*
import java.time.Instant
import com.ruchij.core.types.TimeUtils
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*
import scala.language.postfixOps

class BackgroundServiceImplSpec extends AnyFlatSpec with Matchers {

  private val timestamp = TimeUtils.instantOf(2024, 5, 15, 10, 30)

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
    ScheduledVideoDownload(timestamp, timestamp, SchedulingStatus.Queued, 0L, sampleVideoMetadata, None, None)

  class StubApiSchedulingService extends ApiSchedulingService[IO] {
    var updatedProgress: List[(String, Instant, Long)] = List.empty

    override def updateDownloadProgress(
      id: String,
      timestamp: Instant,
      downloadedBytes: Long
    ): IO[ScheduledVideoDownload] = {
      updatedProgress = updatedProgress :+ (id, timestamp, downloadedBytes)
      IO.pure(sampleScheduledVideoDownload.copy(downloadedBytes = downloadedBytes))
    }

    override def schedule(uri: org.http4s.Uri, userId: String): IO[ScheduledVideoResult] =
      IO.pure(ScheduledVideoResult.AlreadyScheduled(sampleScheduledVideoDownload))

    override def search(
      term: Option[String],
      videoUrls: Option[cats.data.NonEmptyList[org.http4s.Uri]],
      durationRange: RangeValue[FiniteDuration],
      sizeRange: RangeValue[Long],
      pageNumber: Int,
      pageSize: Int,
      sortBy: com.ruchij.core.services.models.SortBy,
      order: com.ruchij.core.services.models.Order,
      schedulingStatuses: Option[cats.data.NonEmptyList[SchedulingStatus]],
      videoSites: Option[cats.data.NonEmptyList[VideoSite]],
      maybeUserId: Option[String]
    ): IO[Seq[ScheduledVideoDownload]] = IO.pure(Seq.empty)

    override def getById(id: String, maybeUserId: Option[String]): IO[ScheduledVideoDownload] =
      IO.pure(sampleScheduledVideoDownload)

    override def retryFailed(maybeUserId: Option[String]): IO[Seq[ScheduledVideoDownload]] =
      IO.pure(Seq.empty)

    override def updateSchedulingStatus(
      id: String,
      status: SchedulingStatus,
      maybeUserId: Option[String]
    ): IO[ScheduledVideoDownload] =
      IO.pure(sampleScheduledVideoDownload.copy(status = status))

    override def updateWorkerStatus(workerStatus: WorkerStatus): IO[Unit] = IO.unit

    override val getWorkerStatus: IO[WorkerStatus] = IO.pure(WorkerStatus.Available)

    override def deleteById(id: String, maybeUserId: Option[String]): IO[ScheduledVideoDownload] =
      IO.pure(sampleScheduledVideoDownload)
    override def hasPermission(id: String, userId: String): IO[Boolean] = IO.pure(true)
  }

  class StubSubscriber[A] extends Subscriber[IO, A] {
    override type C[X] = X

    var subscribed = false

    override def subscribe(groupId: String): Stream[IO, A] = {
      subscribed = true
      Stream.empty
    }

    override def commit[H[_]: Foldable: Functor](values: H[A]): IO[Unit] = IO.unit

    override def extractValue(ca: A): A = ca
  }

  "BackgroundServiceImpl.create" should "create a BackgroundServiceImpl with topics" in runIO {
    val apiSchedulingService = new StubApiSchedulingService()
    val downloadProgressSubscriber = new StubSubscriber[DownloadProgress]
    val healthCheckSubscriber = new StubSubscriber[HealthCheckMessage]
    val scheduledVideoDownloadsSubscriber = new StubSubscriber[ScheduledVideoDownload]

    BackgroundServiceImpl
      .create[IO](
        apiSchedulingService,
        downloadProgressSubscriber,
        healthCheckSubscriber,
        scheduledVideoDownloadsSubscriber,
        new StubSubscriber[ScheduledVideoDeletion],
        "test-group"
      )
      .map { service =>
        service must not be null
      }
  }

  // A topic drops messages published before a subscriber has registered, so wait for the subscribers to register
  private def awaitSubscribers[A](topic: Topic[IO, A], count: Int = 1): IO[Unit] =
    topic.subscribers.find(_ >= count).compile.drain.timeout(10.seconds)

  "downloadProgress" should "create a stream from the topic" in runIO {
    for {
      downloadProgressTopic <- Topic[IO, DownloadProgress]
      healthCheckTopic <- Topic[IO, HealthCheckMessage]
      scheduleVideoDownloadsTopic <- Topic[IO, ScheduledVideoDownload]
      scheduledVideoDeletionsTopic <- Topic[IO, ScheduledVideoDeletion]

      service = new BackgroundServiceImpl[IO](
        new StubApiSchedulingService(),
        new StubSubscriber[DownloadProgress],
        downloadProgressTopic,
        new StubSubscriber[HealthCheckMessage],
        healthCheckTopic,
        new StubSubscriber[ScheduledVideoDownload],
        scheduleVideoDownloadsTopic,
        new StubSubscriber[ScheduledVideoDeletion],
        scheduledVideoDeletionsTopic,
        "test-group"
      )

      progress = DownloadProgress("video-1", timestamp, 1024L)

      // Publish and receive in parallel
      received <- service.downloadProgress
        .take(1)
        .compile
        .toList
        .timeout(5 seconds)
        .start
        .flatMap { fiber =>
          awaitSubscribers(downloadProgressTopic) *>
            downloadProgressTopic.publish1(progress) *>
            fiber.joinWithNever
        }

      _ <- IO.delay {
        received must have length 1
        received.head mustBe progress
      }
    } yield ()
  }

  "healthChecks" should "create a stream from the topic" in runIO {
    for {
      downloadProgressTopic <- Topic[IO, DownloadProgress]
      healthCheckTopic <- Topic[IO, HealthCheckMessage]
      scheduleVideoDownloadsTopic <- Topic[IO, ScheduledVideoDownload]
      scheduledVideoDeletionsTopic <- Topic[IO, ScheduledVideoDeletion]

      service = new BackgroundServiceImpl[IO](
        new StubApiSchedulingService(),
        new StubSubscriber[DownloadProgress],
        downloadProgressTopic,
        new StubSubscriber[HealthCheckMessage],
        healthCheckTopic,
        new StubSubscriber[ScheduledVideoDownload],
        scheduleVideoDownloadsTopic,
        new StubSubscriber[ScheduledVideoDeletion],
        scheduledVideoDeletionsTopic,
        "test-group"
      )

      healthCheck = HealthCheckMessage("instance-1", timestamp)

      received <- service.healthChecks
        .take(1)
        .compile
        .toList
        .timeout(10.seconds)
        .start
        .flatMap { fiber =>
          awaitSubscribers(healthCheckTopic) *>
            healthCheckTopic.publish1(healthCheck) *>
            fiber.joinWithNever
        }

      _ <- IO.delay {
        received must have length 1
        received.head mustBe healthCheck
      }
    } yield ()
  }

  "updates" should "create a stream from the topic" in runIO {
    for {
      downloadProgressTopic <- Topic[IO, DownloadProgress]
      healthCheckTopic <- Topic[IO, HealthCheckMessage]
      scheduleVideoDownloadsTopic <- Topic[IO, ScheduledVideoDownload]
      scheduledVideoDeletionsTopic <- Topic[IO, ScheduledVideoDeletion]

      service = new BackgroundServiceImpl[IO](
        new StubApiSchedulingService(),
        new StubSubscriber[DownloadProgress],
        downloadProgressTopic,
        new StubSubscriber[HealthCheckMessage],
        healthCheckTopic,
        new StubSubscriber[ScheduledVideoDownload],
        scheduleVideoDownloadsTopic,
        new StubSubscriber[ScheduledVideoDeletion],
        scheduledVideoDeletionsTopic,
        "test-group"
      )

      received <- service.updates
        .take(1)
        .compile
        .toList
        .timeout(10.seconds)
        .start
        .flatMap { fiber =>
          awaitSubscribers(scheduleVideoDownloadsTopic) *>
            scheduleVideoDownloadsTopic.publish1(sampleScheduledVideoDownload) *>
            fiber.joinWithNever
        }

      _ <- IO.delay {
        received must have length 1
        received.head mustBe sampleScheduledVideoDownload
      }
    } yield ()
  }

  "run" should "start a fiber" in runIO {
    for {
      downloadProgressTopic <- Topic[IO, DownloadProgress]
      healthCheckTopic <- Topic[IO, HealthCheckMessage]
      scheduleVideoDownloadsTopic <- Topic[IO, ScheduledVideoDownload]
      scheduledVideoDeletionsTopic <- Topic[IO, ScheduledVideoDeletion]

      service = new BackgroundServiceImpl[IO](
        new StubApiSchedulingService(),
        new StubSubscriber[DownloadProgress],
        downloadProgressTopic,
        new StubSubscriber[HealthCheckMessage],
        healthCheckTopic,
        new StubSubscriber[ScheduledVideoDownload],
        scheduleVideoDownloadsTopic,
        new StubSubscriber[ScheduledVideoDeletion],
        scheduledVideoDeletionsTopic,
        "test-group"
      )

      fiber <- service.run
      _ <- IO.sleep(100.millis)
      _ <- fiber.cancel
    } yield ()
  }

  "publishToTopic" should "forward messages from subscriber to topic" in runIO {
    val progress = DownloadProgress("video-1", timestamp, 1024L)

    class EmittingSubscriber extends StubSubscriber[DownloadProgress] {
      override def subscribe(groupId: String): Stream[IO, DownloadProgress] = {
        subscribed = true
        Stream.emit(progress)
      }
    }

    for {
      downloadProgressTopic <- Topic[IO, DownloadProgress]
      healthCheckTopic <- Topic[IO, HealthCheckMessage]
      scheduleVideoDownloadsTopic <- Topic[IO, ScheduledVideoDownload]
      scheduledVideoDeletionsTopic <- Topic[IO, ScheduledVideoDeletion]

      subscriber = new EmittingSubscriber()

      service = new BackgroundServiceImpl[IO](
        new StubApiSchedulingService(),
        subscriber,
        downloadProgressTopic,
        new StubSubscriber[HealthCheckMessage],
        healthCheckTopic,
        new StubSubscriber[ScheduledVideoDownload],
        scheduleVideoDownloadsTopic,
        new StubSubscriber[ScheduledVideoDeletion],
        scheduledVideoDeletionsTopic,
        "test-group"
      )

      // Start receiving from topic before running the service
      receivedFiber <- downloadProgressTopic
        .subscribe(10)
        .take(1)
        .compile
        .toList
        .timeout(10.seconds)
        .start
      _ <- awaitSubscribers(downloadProgressTopic)

      // Start the service
      fiber <- service.run

      received <- receivedFiber.joinWithNever

      _ <- fiber.cancel

      _ <- IO.delay {
        subscriber.subscribed mustBe true
        received must have length 1
        received.head mustBe progress
      }
    } yield ()
  }

  "updateScheduledVideoDownloads" should "batch and update download progress" in runIO {
    val apiSchedulingService = new StubApiSchedulingService()

    for {
      downloadProgressTopic <- Topic[IO, DownloadProgress]
      healthCheckTopic <- Topic[IO, HealthCheckMessage]
      scheduleVideoDownloadsTopic <- Topic[IO, ScheduledVideoDownload]
      scheduledVideoDeletionsTopic <- Topic[IO, ScheduledVideoDeletion]

      service = new BackgroundServiceImpl[IO](
        apiSchedulingService,
        new StubSubscriber[DownloadProgress],
        downloadProgressTopic,
        new StubSubscriber[HealthCheckMessage],
        healthCheckTopic,
        new StubSubscriber[ScheduledVideoDownload],
        scheduleVideoDownloadsTopic,
        new StubSubscriber[ScheduledVideoDeletion],
        scheduledVideoDeletionsTopic,
        "test-group"
      )

      // Virtual time, so that the 5 second batch window elapses without waiting for it
      _ <- TestControl.executeEmbed {
        for {
          fiber <- service.run
          // The service subscribes to the topic itself
          _ <- awaitSubscribers(downloadProgressTopic)

          _ <- downloadProgressTopic.publish1(DownloadProgress("video-1", timestamp, 1024L))
          _ <- downloadProgressTopic.publish1(DownloadProgress("video-1", timestamp.plusSeconds(1), 2048L))
          _ <- downloadProgressTopic.publish1(DownloadProgress("video-2", timestamp, 512L))

          _ <- IO.sleep(6 seconds)
          _ <- fiber.cancel
        } yield ()
      }

      _ <- IO.delay {
        // One update per video in the batch, with the most bytes downloaded
        apiSchedulingService.updatedProgress.toSet mustBe
          Set(("video-1", timestamp.plusSeconds(1), 2048L), ("video-2", timestamp, 512L))
        apiSchedulingService.updatedProgress.size mustBe 2
      }
    } yield ()
  }

  "healthChecks topic" should "receive messages from health check subscriber" in runIO {
    val healthCheck = HealthCheckMessage("instance-1", timestamp)

    class EmittingHealthSubscriber extends StubSubscriber[HealthCheckMessage] {
      override def subscribe(groupId: String): Stream[IO, HealthCheckMessage] = {
        subscribed = true
        Stream.sleep_[IO](500.millis) ++ Stream.emit(healthCheck)
      }
    }

    for {
      downloadProgressTopic <- Topic[IO, DownloadProgress]
      healthCheckTopic <- Topic[IO, HealthCheckMessage]
      scheduleVideoDownloadsTopic <- Topic[IO, ScheduledVideoDownload]
      scheduledVideoDeletionsTopic <- Topic[IO, ScheduledVideoDeletion]

      subscriber = new EmittingHealthSubscriber()

      service = new BackgroundServiceImpl[IO](
        new StubApiSchedulingService(),
        new StubSubscriber[DownloadProgress],
        downloadProgressTopic,
        subscriber,
        healthCheckTopic,
        new StubSubscriber[ScheduledVideoDownload],
        scheduleVideoDownloadsTopic,
        new StubSubscriber[ScheduledVideoDeletion],
        scheduledVideoDeletionsTopic,
        "test-group"
      )

      // Start receiving from topic BEFORE starting the service
      receivedFiber <- healthCheckTopic
        .subscribe(10)
        .take(1)
        .compile
        .toList
        .timeout(30 seconds)
        .start

      _ <- awaitSubscribers(healthCheckTopic)

      // Start the service
      fiber <- service.run

      received <- receivedFiber.joinWithNever

      _ <- fiber.cancel

      _ <- IO.delay {
        subscriber.subscribed mustBe true
        received must have length 1
        received.head mustBe healthCheck
      }
    } yield ()
  }

  "scheduled video download updates topic" should "receive messages from subscriber" in runIO {
    for {
      gate <- Deferred[IO, Unit]

      subscriber = new StubSubscriber[ScheduledVideoDownload] {
        override def subscribe(groupId: String): Stream[IO, ScheduledVideoDownload] = {
          subscribed = true
          Stream.exec(gate.get) ++ Stream.emit(sampleScheduledVideoDownload)
        }
      }

      downloadProgressTopic <- Topic[IO, DownloadProgress]
      healthCheckTopic <- Topic[IO, HealthCheckMessage]
      scheduleVideoDownloadsTopic <- Topic[IO, ScheduledVideoDownload]
      scheduledVideoDeletionsTopic <- Topic[IO, ScheduledVideoDeletion]

      service = new BackgroundServiceImpl[IO](
        new StubApiSchedulingService(),
        new StubSubscriber[DownloadProgress],
        downloadProgressTopic,
        new StubSubscriber[HealthCheckMessage],
        healthCheckTopic,
        subscriber,
        scheduleVideoDownloadsTopic,
        new StubSubscriber[ScheduledVideoDeletion],
        scheduledVideoDeletionsTopic,
        "test-group"
      )

      // Start receiving from topic
      receivedFiber <- scheduleVideoDownloadsTopic
        .subscribe(10)
        .take(1)
        .compile
        .toList
        .timeout(30 seconds)
        .start

      // Start the service
      fiber <- service.run

      // Release the gate so the stub emits once the topic subscriber has registered
      _ <- awaitSubscribers(scheduleVideoDownloadsTopic)
      _ <- gate.complete(())

      received <- receivedFiber.joinWithNever

      _ <- fiber.cancel

      _ <- IO.delay {
        subscriber.subscribed mustBe true
        received must have length 1
        received.head mustBe sampleScheduledVideoDownload
      }
    } yield ()
  }

  "Progress" should "continue after a deleted video" in runIO {
    TestControl.executeEmbed {
      val scheduling = new StubApiSchedulingService {
        override def updateDownloadProgress(id: String, time: Instant, bytes: Long): IO[ScheduledVideoDownload] =
          if (id == "deleted") IO.raiseError(com.ruchij.core.exceptions.ResourceNotFoundException("deleted"))
          else if (id == "failed") IO.raiseError(new RuntimeException("Database temporarily unavailable"))
          else super.updateDownloadProgress(id, time, bytes)
      }
      val source = new StubSubscriber[DownloadProgress] {
        override def subscribe(groupId: String): Stream[IO, DownloadProgress] =
          Stream.emit(DownloadProgress("deleted", timestamp, 1L)).covary[IO].delayBy(1.second) ++
            Stream.emit(DownloadProgress("failed", timestamp, 1L)) ++
            Stream.emit(DownloadProgress("valid", timestamp, 2L)).covary[IO].delayBy(10.seconds)
      }
      for {
        service <- BackgroundServiceImpl.create[IO](
          scheduling,
          source,
          new StubSubscriber[HealthCheckMessage],
          new StubSubscriber[ScheduledVideoDownload],
          new StubSubscriber[ScheduledVideoDeletion],
          "test-group"
        )
        fiber <- service.run
        _ <- IO.sleep(20.seconds)
        _ <- fiber.cancel
        result <- fiber.join
        _ <- IO { withClue(result.toString) { scheduling.updatedProgress.map(_._1) must contain("valid") } }
      } yield ()
    }
  }

  "A subscription" should "resume after an interrupted connection" in runIO {
    TestControl.executeEmbed {
      for {
        attempts <- IO.ref(0)
        scheduling = new StubApiSchedulingService
        source = new StubSubscriber[DownloadProgress] {
          override def subscribe(groupId: String): Stream[IO, DownloadProgress] =
            Stream.eval(attempts.getAndUpdate(_ + 1)).flatMap {
              case 0 => Stream.raiseError[IO](new RuntimeException("Connection interrupted"))
              case _ => Stream.emit(DownloadProgress("resumed", timestamp, 42L))
            }
        }
        service <- BackgroundServiceImpl.create[IO](
          scheduling,
          source,
          new StubSubscriber[HealthCheckMessage],
          new StubSubscriber[ScheduledVideoDownload],
          new StubSubscriber[ScheduledVideoDeletion],
          "test-group"
        )
        fiber <- service.run
        _ <- IO.sleep(15.seconds)
        _ <- fiber.cancel
        _ <- IO { scheduling.updatedProgress.map(_._1) mustBe List("resumed") }
      } yield ()
    }
  }

}
