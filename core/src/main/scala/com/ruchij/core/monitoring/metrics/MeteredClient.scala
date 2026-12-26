package com.ruchij.core.monitoring.metrics

import cats.effect.kernel.{Async, Clock, Resource}
import cats.implicits.*
import com.ruchij.core.monitoring.metrics.Metrics.*
import org.http4s.client.Client

object MeteredClient {

  /** Requests are not tagged with their host, since videos are fetched from any number of hosts */
  def apply[F[_]: Async](metrics: Metrics[F], name: String, client: Client[F]): Client[F] =
    Client[F] { request =>
      for {
        start <- Resource.eval(Clock[F].monotonic)
        result <- client.run(request).attempt

        _ <- Resource.eval {
          metrics.recordSince(
            TimerMetric.HttpClientRequest,
            start,
            "client" -> name,
            "method" -> request.method.name,
            "status" -> result.fold(_ => Outcomes.Error, _.status.code.toString)
          )
        }

        response <- Resource.eval(result.liftTo[F])
      } yield response
    }
}
