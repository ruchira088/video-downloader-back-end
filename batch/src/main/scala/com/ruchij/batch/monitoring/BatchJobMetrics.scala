package com.ruchij.batch.monitoring

import cats.effect.kernel.Async
import com.ruchij.batch.services.detection.BatchDuplicateDetectionService
import com.ruchij.batch.services.sync.SynchronizationService
import com.ruchij.batch.services.sync.models.SynchronizationResult
import com.ruchij.core.monitoring.metrics.Metrics.*
import com.ruchij.core.monitoring.metrics.{Metrics, TimerMetric}

import scala.concurrent.duration.FiniteDuration

/** Times the jobs that the batch application runs in the background, besides downloading videos */
object BatchJobMetrics {
  private val Job = TimerMetric("batch.job", "Background jobs of the batch application", TimerMetric.JobBuckets)

  def synchronizationService[F[_]: Async](
    metrics: Metrics[F],
    delegate: SynchronizationService[F]
  ): SynchronizationService[F] =
    new SynchronizationService[F] {
      override val sync: F[SynchronizationResult] = metrics.time(Job, "task" -> "video-sync")(delegate.sync)
    }

  def duplicateDetectionService[F[_]: Async](
    metrics: Metrics[F],
    delegate: BatchDuplicateDetectionService[F]
  ): BatchDuplicateDetectionService[F] =
    new BatchDuplicateDetectionService[F] {
      override def detect: F[Map[FiniteDuration, Set[Set[String]]]] = delegate.detect

      override def run: F[Unit] = metrics.time(Job, "task" -> "duplicate-detection")(delegate.run)
    }
}
