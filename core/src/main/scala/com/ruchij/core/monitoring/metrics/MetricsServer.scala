package com.ruchij.core.monitoring.metrics

import cats.effect.kernel.{Async, Resource}
import cats.implicits.*
import com.ruchij.core.config.MetricsConfiguration
import fs2.io.net.Network
import org.http4s.dsl.Http4sDsl
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.server.Server
import org.http4s.{Header, HttpApp, HttpRoutes}
import org.typelevel.ci.CIStringSyntax

/** Serves the metrics on a port of their own, which isn't exposed by the ingress, as they need no authentication. */
object MetricsServer {
  private val PrometheusContentType = "text/plain; version=0.0.4; charset=utf-8"

  def create[F[_]: Async: Network](
    metricsConfiguration: MetricsConfiguration,
    prometheusMetrics: PrometheusMetrics[F]
  ): Resource[F, Server] =
    EmberServerBuilder
      .default[F]
      .withHost(metricsConfiguration.host)
      .withPort(metricsConfiguration.port)
      .withHttpApp(routes(prometheusMetrics))
      .build

  def routes[F[_]: Async](prometheusMetrics: PrometheusMetrics[F]): HttpApp[F] = {
    val dsl = new Http4sDsl[F] {}
    import dsl.*

    HttpRoutes
      .of[F] { case GET -> Root / "metrics" =>
        prometheusMetrics.scrape
          .flatMap(metrics => Ok(metrics))
          .map(_.putHeaders(Header.Raw(ci"Content-Type", PrometheusContentType)))
      }
      .orNotFound
  }
}
