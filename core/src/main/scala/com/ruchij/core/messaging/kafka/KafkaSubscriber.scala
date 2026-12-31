package com.ruchij.core.messaging.kafka

import cats.Parallel
import cats.effect.Async
import cats.implicits.*
import cats.{Foldable, Functor}
import com.ruchij.core.config.KafkaConfiguration
import com.ruchij.core.logging.Logger
import com.ruchij.core.messaging.{MessagingTopic, Subscriber}
import com.ruchij.core.messaging.models.CommittableRecord
import fs2.Stream
import fs2.kafka.*

class KafkaSubscriber[F[_]: Async: Parallel, A](kafkaConfiguration: KafkaConfiguration)(using topic: MessagingTopic[A])
    extends Subscriber[F, A] {
  override type C[X] = CommittableRecord[CommittableConsumerRecord[F, Unit, *], X]

  private val logger = Logger[KafkaSubscriber[F, A]]

  override def subscribe(groupId: String): Stream[F, CommittableRecord[CommittableConsumerRecord[F, Unit, *], A]] =
    Stream
      .eval(logger.info[F](s"$groupId subscribed to topic=${kafkaConfiguration.topicName(topic.name)}"))
      .productR {
        Stream
          .resource {
            KafkaConsumer.resource {
              ConsumerSettings[F, Unit, A](GenericDeserializer[F, Unit], topic.deserializer[F](kafkaConfiguration))
                .withBootstrapServers(kafkaConfiguration.bootstrapServers)
                .withAutoOffsetReset(if (topic.startFromEarliest) AutoOffsetReset.Earliest else AutoOffsetReset.Latest)
                .withGroupId(kafkaConfiguration.topicName(groupId))
            }
          }
          .evalTap(_.subscribeTo(kafkaConfiguration.topicName(topic.name)))
          .flatMap {
            _.stream.evalMap { committableConsumerRecord =>
              logger
                .trace[F](
                  s"Received: topic=${committableConsumerRecord.record.topic}, value=${committableConsumerRecord.record.value}"
                )
                .as {
                  CommittableRecord(committableConsumerRecord.record.value, committableConsumerRecord)
                }
            }
          }
      }

  override def commit[H[_]: Foldable: Functor](
    values: H[CommittableRecord[CommittableConsumerRecord[F, Unit, *], A]]
  ): F[Unit] =
    CommittableOffsetBatch.fromFoldable(values.map(_.raw.offset)).commit

  override def extractValue(ca: CommittableRecord[CommittableConsumerRecord[F, Unit, *], A]): A = ca.value
}
