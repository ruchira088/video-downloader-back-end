package com.ruchij.core.monitoring.metrics

import cats.effect.kernel.Async
import com.ruchij.core.monitoring.metrics.Metrics.*
import com.ruchij.core.services.cli.CliCommandRunner
import fs2.Stream

class MeteredCliCommandRunner[F[_]: Async](metrics: Metrics[F], delegate: CliCommandRunner[F])
    extends CliCommandRunner[F] {

  override def run(arguments: List[String]): Stream[F, String] = {
    val program = arguments.headOption.fold("unknown")(_.split('/').last)

    metrics.timeStream(TimerMetric.CliCommand, "program" -> program)(delegate.run(arguments))
  }
}
