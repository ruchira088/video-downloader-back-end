package com.ruchij.core.monitoring.metrics

import cats.effect.kernel.{Resource, Sync}
import cats.implicits.*
import io.micrometer.core.instrument.binder.jvm.{ClassLoaderMetrics, JvmGcMetrics, JvmMemoryMetrics, JvmThreadMetrics}
import io.micrometer.core.instrument.binder.system.{FileDescriptorMetrics, ProcessorMetrics, UptimeMetrics}
import io.micrometer.prometheusmetrics.{PrometheusConfig, PrometheusMeterRegistry}

/** Metrics along with `scrape`, which renders their current values in the Prometheus text format. */
final class PrometheusMetrics[F[_]] private (val metrics: Metrics[F], val scrape: F[String])

object PrometheusMetrics {

  /** Every metric is tagged with the application's name, as the API and batch share most of their metrics */
  def create[F[_]: Sync](application: String): Resource[F, PrometheusMetrics[F]] =
    for {
      registry <- Resource.make {
        Sync[F].delay {
          val prometheusMeterRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
          prometheusMeterRegistry.config().commonTags("application", application): Unit
          prometheusMeterRegistry
        }
      }(prometheusMeterRegistry => Sync[F].delay(prometheusMeterRegistry.close()))

      jvmGcMetrics <- Resource.fromAutoCloseable(Sync[F].delay(new JvmGcMetrics()))

      _ <- Resource.eval {
        List(
          jvmGcMetrics,
          new JvmMemoryMetrics(),
          new JvmThreadMetrics(),
          new ClassLoaderMetrics(),
          new ProcessorMetrics(),
          new FileDescriptorMetrics(),
          new UptimeMetrics()
        ).traverse_(meterBinder => Sync[F].delay(meterBinder.bindTo(registry)))
      }
    } yield new PrometheusMetrics[F](new MicrometerMetrics[F](registry), Sync[F].delay(registry.scrape()))
}
