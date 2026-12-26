package com.ruchij.batch.monitoring

import cats.effect.kernel.Async
import com.ruchij.batch.daos.workers.models.Worker
import com.ruchij.batch.services.scheduler.Scheduler.PausedVideoDownload
import com.ruchij.batch.services.worker.WorkExecutor
import com.ruchij.core.daos.scheduling.models.ScheduledVideoDownload
import com.ruchij.core.daos.video.models.Video
import com.ruchij.core.monitoring.metrics.Metrics.*
import com.ruchij.core.monitoring.metrics.{Metrics, TimerMetric}
import fs2.Stream

class MeteredWorkExecutor[F[_]: Async](metrics: Metrics[F], delegate: WorkExecutor[F]) extends WorkExecutor[F] {

  override def execute(
    scheduledVideoDownload: ScheduledVideoDownload,
    worker: Worker,
    interrupt: Stream[F, Boolean],
    retries: Int
  ): F[Video] =
    metrics.active("batch.downloads.active").surround {
      metrics.timeClassified(
        MeteredWorkExecutor.Download,
        "site" -> scheduledVideoDownload.videoMetadata.videoSite.name
      ) {
        case PausedVideoDownload => "paused"
        case _ => Outcomes.Error
      }(delegate.execute(scheduledVideoDownload, worker, interrupt, retries))
    }
}

object MeteredWorkExecutor {
  private val Download =
    TimerMetric("batch.download", "Downloading a video and taking its snapshots", TimerMetric.JobBuckets)
}
