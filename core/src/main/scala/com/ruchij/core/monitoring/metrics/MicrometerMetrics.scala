package com.ruchij.core.monitoring.metrics

import cats.effect.kernel.{Resource, Sync}
import cats.implicits.*
import com.ruchij.core.logging.Logger
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory
import io.micrometer.core.instrument.{Counter, Gauge, MeterRegistry, Tag, Timer}

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.jdk.DurationConverters.*

class MicrometerMetrics[F[_]: Sync](meterRegistry: MeterRegistry) extends Metrics[F] {
  private val logger = Logger[MicrometerMetrics[F]]

  private val activeCounts = new ConcurrentHashMap[(String, Seq[(String, String)]), AtomicLong]()

  override def record(timer: TimerMetric, duration: FiniteDuration, tags: (String, String)*): F[Unit] =
    safely(timer.name) {
      Timer
        .builder(timer.name)
        .description(timer.description)
        .serviceLevelObjectives(timer.buckets.map(_.toJava)*)
        .tags(asTags(tags))
        .register(meterRegistry)
        .record(duration.toJava)
    }

  override def increment(counter: String, amount: Double, tags: (String, String)*): F[Unit] =
    safely(counter) {
      Counter.builder(counter).tags(asTags(tags)).register(meterRegistry).increment(amount)
    }

  override def active(gauge: String, tags: (String, String)*): Resource[F, Unit] = {
    def add(delta: Long): F[Unit] =
      safely(gauge) {
        activeCounts
          .computeIfAbsent(
            (gauge, tags.toList),
            _ => {
              val count = new AtomicLong()
              val _ = Gauge
                .builder(gauge, count, (value: AtomicLong) => value.doubleValue)
                .tags(asTags(tags))
                // Otherwise the gauge turns into NaN when this instance is garbage collected before the registry
                .strongReference(true)
                .register(meterRegistry)
              count
            }
          )
          .addAndGet(delta): Unit
      }

    Resource.make(add(1))(_ => add(-1))
  }

  override def monitorConnectionPool(dataSource: HikariDataSource): F[Unit] =
    safely("hikaricp") {
      dataSource.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(meterRegistry))
    }

  private def asTags(tags: Seq[(String, String)]): java.lang.Iterable[Tag] =
    tags.map { case (name, value) => Tag.of(name, value) }.asJava

  private def safely(name: String)(block: => Unit): F[Unit] =
    Sync[F].delay(block).handleErrorWith(throwable => logger.error[F](s"Unable to record the metric $name", throwable))
}
