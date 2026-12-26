package com.ruchij.api.web.middleware

import cats.data.Kleisli
import cats.effect.kernel.{Async, Clock, MonadCancel, Outcome}
import cats.implicits.*
import com.ruchij.core.monitoring.metrics.Metrics.*
import com.ruchij.core.monitoring.metrics.{Metrics, TimerMetric}
import fs2.Stream
import org.http4s.headers.`Content-Type`
import org.http4s.{HttpApp, MediaType, Method, Request, Response, Status}

/** Records the requests served by the API.
  *
  * A response is ready before its body has been sent, so the two are timed separately: `http.server.requests` is how
  * long the API took to answer, whereas `http.server.response.body` mostly depends on the size of the body and the
  * client's connection.
  */
object HttpServerMetrics {
  private val Requests =
    TimerMetric("http.server.requests", "HTTP requests, until the response is ready", TimerMetric.LatencyBuckets)

  private val ResponseBody =
    TimerMetric("http.server.response.body", "Sending the body of HTTP responses", TimerMetric.LatencyBuckets)

  private val ActiveRequests = "http.server.requests.active"
  private val EventStreams = "http.server.event.streams"
  private val ResponseBytes = "http.server.response.bytes"

  private val KnownMethods: Set[Method] =
    Set(Method.GET, Method.HEAD, Method.POST, Method.PUT, Method.PATCH, Method.DELETE, Method.OPTIONS)

  def apply[F[_]: Async](metrics: Metrics[F])(httpApp: HttpApp[F]): HttpApp[F] =
    Kleisli { (request: Request[F]) =>
      val endpoint = Endpoints.of(request.uri.path)
      // HTTP allows any token to be used as a method
      val method = if (KnownMethods.contains(request.method)) request.method.name else "OTHER"

      Clock[F].monotonic
        .flatMap { start =>
          MonadCancel[F].guaranteeCase(metrics.active(ActiveRequests).surround(httpApp.run(request))) { outcome =>
            def record(status: String): F[Unit] =
              metrics.recordSince(Requests, start, "method" -> method, "route" -> endpoint, "status" -> status)

            outcome match {
              case Outcome.Succeeded(result) => result.flatMap(response => record(response.status.code.toString))
              case Outcome.Errored(_) => record(Status.InternalServerError.code.toString)
              case Outcome.Canceled() => record(Outcomes.Canceled)
            }
          }
        }
        .map(response => response.withBodyStream(meteredBody(metrics, endpoint, response)))
    }

  private def meteredBody[F[_]: Async](
    metrics: Metrics[F],
    endpoint: String,
    response: Response[F]
  ): Stream[F, Byte] = {
    val body = metrics.countElements(ResponseBytes, "route" -> endpoint)(response.body)

    // Event streams stay open for as long as the client is connected, so there is no meaningful duration to record
    if (response.headers.get[`Content-Type`].exists(_.mediaType.satisfies(MediaType.`text/event-stream`)))
      Stream.resource(metrics.active(EventStreams, "route" -> endpoint)).flatMap(_ => body)
    else
      metrics.timeStream(ResponseBody, "route" -> endpoint)(body)
  }
}
