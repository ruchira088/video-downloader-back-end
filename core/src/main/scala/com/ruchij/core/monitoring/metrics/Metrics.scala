package com.ruchij.core.monitoring.metrics

import cats.Applicative
import cats.effect.kernel.{Async, Clock, MonadCancel, Outcome, Resource}
import cats.implicits.*
import com.zaxxer.hikari.HikariDataSource
import fs2.Stream

import scala.concurrent.duration.FiniteDuration

/** Records metrics about the application. Recording never fails the caller, because losing a measurement is always
  * better than failing the work that was being measured.
  *
  * A metric must always be recorded with the same tag names, as Prometheus rejects a metric whose labels vary. Tags
  * must not be named after the labels that Prometheus sets on the pods it scrapes: `job`, `instance`, `namespace`,
  * `pod`, `container` and `endpoint`. It would replace their values with its own.
  */
trait Metrics[F[_]] {
  def record(timer: TimerMetric, duration: FiniteDuration, tags: (String, String)*): F[Unit]

  def increment(counter: String, amount: Double, tags: (String, String)*): F[Unit]

  /** Counts the resource in the gauge for as long as it is held */
  def active(gauge: String, tags: (String, String)*): Resource[F, Unit]

  def monitorConnectionPool(dataSource: HikariDataSource): F[Unit]
}

object Metrics {
  val OutcomeTag = "outcome"

  object Outcomes {
    val Success = "success"
    val Error = "error"
    val Canceled = "canceled"
  }

  def noOp[F[_]: Applicative]: Metrics[F] =
    new Metrics[F] {
      override def record(timer: TimerMetric, duration: FiniteDuration, tags: (String, String)*): F[Unit] =
        Applicative[F].unit

      override def increment(counter: String, amount: Double, tags: (String, String)*): F[Unit] =
        Applicative[F].unit

      override def active(gauge: String, tags: (String, String)*): Resource[F, Unit] = Resource.unit[F]

      override def monitorConnectionPool(dataSource: HikariDataSource): F[Unit] = Applicative[F].unit
    }

  extension [F[_]: Async](metrics: Metrics[F]) {

    /** Times the effect, adding an `outcome` tag */
    def time[A](timer: TimerMetric, tags: (String, String)*)(fa: F[A]): F[A] =
      timeClassified(timer, tags*)(_ => Outcomes.Error)(fa)

    /** Times the effect, where `errorOutcome` tells expected failures apart from genuine errors */
    def timeClassified[A](timer: TimerMetric, tags: (String, String)*)(
      errorOutcome: Throwable => String
    )(fa: F[A]): F[A] =
      Clock[F].monotonic.flatMap { start =>
        MonadCancel[F].guaranteeCase(fa) { outcome =>
          val outcomeTag = outcome match {
            case Outcome.Succeeded(_) => Outcomes.Success
            case Outcome.Errored(throwable) => errorOutcome(throwable)
            case Outcome.Canceled() => Outcomes.Canceled
          }

          metrics.recordSince(timer, start, tags :+ (OutcomeTag -> outcomeTag)*)
        }
      }

    /** Times the stream from when it starts until it ends, adding an `outcome` tag */
    def timeStream[A](timer: TimerMetric, tags: (String, String)*)(stream: Stream[F, A]): Stream[F, A] =
      Stream.eval(Clock[F].monotonic).flatMap { start =>
        stream.onFinalizeCase { exitCase =>
          val outcomeTag = exitCase match {
            case Resource.ExitCase.Succeeded => Outcomes.Success
            case Resource.ExitCase.Errored(_) => Outcomes.Error
            case Resource.ExitCase.Canceled => Outcomes.Canceled
          }

          metrics.recordSince(timer, start, tags :+ (OutcomeTag -> outcomeTag)*)
        }
      }

    def recordSince(timer: TimerMetric, start: FiniteDuration, tags: (String, String)*): F[Unit] =
      Clock[F].monotonic.flatMap(end => metrics.record(timer, end - start, tags*))
  }

  extension [F[_]](metrics: Metrics[F]) {

    /** Counts the elements passing through the stream, without splitting up its chunks */
    def countElements[A](counter: String, tags: (String, String)*)(stream: Stream[F, A]): Stream[F, A] =
      stream.chunks.evalTap(chunk => metrics.increment(counter, chunk.size.toDouble, tags*)).unchunks
  }
}
