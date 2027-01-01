package com.ruchij.core.messaging

import cats.effect.implicits.*
import cats.effect.{Async, Resource}
import cats.implicits.*
import com.ruchij.core.logging.Logger
import fs2.Pipe
import fs2.concurrent.Channel

import scala.concurrent.duration.*

/** Publishes in the background, so that a slow or unavailable message broker never delays or fails the caller. This is
  * only for messages that may be lost: a message that fails to publish, or that arrives while the queue is full, is
  * logged and dropped.
  */
class BackgroundPublisher[F[_]: Async, A] private (channel: Channel[F, A]) extends Publisher[F, A] {
  private val logger = Logger[BackgroundPublisher[F, A]]

  override val publish: Pipe[F, A, Unit] = _.evalMap(publishOne)

  override def publishOne(input: A): F[Unit] =
    channel.trySend(input).flatMap {
      case Right(true) => Async[F].unit
      case Right(false) => logger.warn[F](s"Dropping a message, as too many are waiting to be published: $input")
      case Left(_) => logger.warn[F](s"Dropping a message, as the publisher has been closed: $input")
    }

  private def publishQueued(publisher: Publisher[F, A]): F[Unit] =
    channel.stream
      .foreach { message =>
        publisher.publishOne(message).handleErrorWith { throwable =>
          logger.error[F](s"Dropping a message that could not be published: $message", throwable)
        }
      }
      .compile
      .drain
}

object BackgroundPublisher {

  /** Releasing the resource waits up to `shutdownTimeout` for the queued messages to be published. */
  def create[F[_]: Async, A](
    publisher: Publisher[F, A],
    maxQueued: Int = 1000,
    shutdownTimeout: FiniteDuration = 5.seconds
  ): Resource[F, Publisher[F, A]] =
    Resource
      .eval(Channel.bounded[F, A](maxQueued))
      .flatMap { channel =>
        val backgroundPublisher = new BackgroundPublisher[F, A](channel)

        Resource
          .make(backgroundPublisher.publishQueued(publisher).start) { fiber =>
            // The cancellation is not awaited, as fs2-kafka's send cannot be cancelled while it waits for the brokers
            channel.close.productR(fiber.join.void.timeoutTo(shutdownTimeout, fiber.cancel.start.void))
          }
          .as(backgroundPublisher)
      }
}
