package com.ruchij.batch.monitoring

import cats.effect.IO
import cats.effect.testkit.TestControl
import com.ruchij.batch.daos.workers.models.Worker
import com.ruchij.batch.services.detection.BatchDuplicateDetectionService
import com.ruchij.batch.services.scheduler.Scheduler.PausedVideoDownload
import com.ruchij.batch.services.sync.SynchronizationService
import com.ruchij.batch.services.sync.models.SynchronizationResult
import com.ruchij.batch.services.worker.WorkExecutor
import com.ruchij.core.daos.scheduling.models.{ScheduledVideoDownload, SchedulingStatus}
import com.ruchij.core.daos.video.models.Video
import com.ruchij.core.daos.workers.models.WorkerStatus
import com.ruchij.core.monitoring.metrics.MicrometerMetrics
import com.ruchij.core.test.IOSupport.{error, runIO}
import com.ruchij.core.test.data.CoreTestData
import fs2.Stream
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*

class BatchMetricsSpec extends AnyFlatSpec with Matchers {
  private val worker = Worker("worker-00", WorkerStatus.Active, None, None, None, None)

  private val scheduledVideoDownload =
    ScheduledVideoDownload(
      CoreTestData.Timestamp,
      CoreTestData.Timestamp,
      SchedulingStatus.Active,
      0,
      CoreTestData.YouTubeVideo.videoMetadata,
      None,
      None
    )

  private class Fixture(result: IO[Video]) {
    val registry = new SimpleMeterRegistry()

    val workExecutor: WorkExecutor[IO] =
      new MeteredWorkExecutor[IO](
        new MicrometerMetrics[IO](registry),
        new WorkExecutor[IO] {
          override def execute(
            scheduledVideoDownload: ScheduledVideoDownload,
            worker: Worker,
            interrupt: Stream[IO, Boolean],
            retries: Int
          ): IO[Video] = result
        }
      )

    val download: IO[Video] = workExecutor.execute(scheduledVideoDownload, worker, Stream.empty, 5)

    def seconds(outcome: String): Double =
      registry
        .get("batch.download")
        .tags("site", scheduledVideoDownload.videoMetadata.videoSite.name, "outcome", outcome)
        .timer()
        .totalTime(TimeUnit.SECONDS)

    def active: Double = registry.get("batch.downloads.active").gauge().value()
  }

  "MeteredWorkExecutor" should "time downloads by video site and count the ones in progress" in runIO {
    val fixture = new Fixture(IO.sleep(60.seconds).as(CoreTestData.YouTubeVideo))
    import fixture.*

    TestControl
      .executeEmbed {
        for {
          fiber <- download.start
          whileDownloading <- IO.sleep(1.second).as(()).map(_ => active)
          video <- fiber.joinWithNever
        } yield (whileDownloading, video)
      }
      .map { result =>
        result mustBe (1d, CoreTestData.YouTubeVideo)
        active mustBe 0
        seconds("success") mustBe 60
      }
  }

  it should "not count a paused download as an error" in runIO {
    val paused = new Fixture(IO.raiseError(PausedVideoDownload))
    val failed = new Fixture(IO.raiseError(new RuntimeException("failure")))

    for {
      throwable <- paused.download.error
      _ <- failed.download.error
    } yield {
      throwable mustBe PausedVideoDownload
      paused.registry.get("batch.download").tags("outcome", "paused").timer().count() mustBe 1
      failed.registry.get("batch.download").tags("outcome", "error").timer().count() mustBe 1
    }
  }

  "BatchJobMetrics" should "time video synchronization and duplicate detection" in runIO {
    val registry = new SimpleMeterRegistry()
    val metrics = new MicrometerMetrics[IO](registry)
    def count(task: String, outcome: String) =
      registry.get("batch.job").tags("task", task, "outcome", outcome).timer().count()

    val synchronizationService = BatchJobMetrics.synchronizationService[IO](
      metrics,
      new SynchronizationService[IO] {
        override val sync: IO[SynchronizationResult] = IO.raiseError(new RuntimeException("failure"))
      }
    )
    val duplicateDetectionService = BatchJobMetrics.duplicateDetectionService[IO](
      metrics,
      new BatchDuplicateDetectionService[IO] {
        override def detect: IO[Map[FiniteDuration, Set[Set[String]]]] = IO.pure(Map.empty)
        override def run: IO[Unit] = IO.unit
      }
    )

    for {
      _ <- synchronizationService.sync.error
      _ <- duplicateDetectionService.run
    } yield {
      count("video-sync", "error") mustBe 1
      count("duplicate-detection", "success") mustBe 1
    }
  }
}
