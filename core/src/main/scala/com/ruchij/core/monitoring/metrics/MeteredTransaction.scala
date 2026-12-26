package com.ruchij.core.monitoring.metrics

import cats.effect.kernel.Async
import cats.~>
import com.ruchij.core.monitoring.metrics.Metrics.*

object MeteredTransaction {

  /** @param component
    *   the service that runs the transactions
    */
  def apply[F[_]: Async, G[_]](metrics: Metrics[F], component: String, transaction: G ~> F): G ~> F =
    new (G ~> F) {
      override def apply[A](ga: G[A]): F[A] =
        metrics.time(TimerMetric.DatabaseTransaction, "component" -> component)(transaction(ga))
    }
}
