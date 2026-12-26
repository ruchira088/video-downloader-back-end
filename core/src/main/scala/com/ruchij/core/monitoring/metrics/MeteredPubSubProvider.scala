package com.ruchij.core.monitoring.metrics

import cats.effect.kernel.{Async, Resource}
import cats.implicits.*
import cats.{Foldable, Functor, ~>}
import com.ruchij.core.messaging.{MessagingTopic, PubSub, PubSubProvider}
import com.ruchij.core.monitoring.metrics.Metrics.*
import doobie.ConnectionIO
import fs2.{Pipe, Stream}

/** Metrics are tagged with the topic but not the consumer group, as some group IDs are unique to an instance. */
class MeteredPubSubProvider[F[_]: Async](metrics: Metrics[F], delegate: PubSubProvider[F]) extends PubSubProvider[F] {
  private val MessagesCounter = "messaging.messages"

  override def pubSub[A: MessagingTopic]: Resource[F, PubSub[F, A]] =
    delegate.pubSub[A].map(pubSub => metered(summon[MessagingTopic[A]].name, pubSub))

  override def connectivityCheck: Resource[F, F[Unit]] = delegate.connectivityCheck

  override val messageTransaction: Option[ConnectionIO ~> F] = delegate.messageTransaction

  private def metered[A](topic: String, pubSub: PubSub[F, A]): PubSub[F, A] =
    new PubSub[F, A] {
      private val published = Seq("topic" -> topic, "direction" -> "published")
      private val consumed = Seq("topic" -> topic, "direction" -> "consumed")

      override type C[X] = pubSub.C[X]

      override val publish: Pipe[F, A, Unit] =
        input => pubSub.publish(metrics.countElements(MessagesCounter, published*)(input))

      override def publishOne(input: A): F[Unit] =
        metrics
          .time(TimerMetric.MessagePublish, "topic" -> topic)(pubSub.publishOne(input))
          .productR(metrics.increment(MessagesCounter, 1, published*))

      override def subscribe(groupId: String): Stream[F, pubSub.C[A]] =
        metrics.countElements(MessagesCounter, consumed*)(pubSub.subscribe(groupId))

      override def commit[H[_]: Foldable: Functor](values: H[pubSub.C[A]]): F[Unit] = pubSub.commit(values)

      override def extractValue(ca: pubSub.C[A]): A = pubSub.extractValue(ca)
    }
}
