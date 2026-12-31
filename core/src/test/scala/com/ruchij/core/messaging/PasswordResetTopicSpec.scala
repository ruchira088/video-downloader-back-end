package com.ruchij.core.messaging

import cats.effect.IO
import com.ruchij.core.config.PubsubConfiguration
import com.ruchij.core.external.containers.ContainerCoreResourcesProvider
import com.ruchij.core.messaging.PubSub.PubsubType
import com.ruchij.core.messaging.models.PasswordResetRequested
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.types.TimeUtils
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers
import scala.concurrent.duration.*

class PasswordResetTopicSpec extends AnyFlatSpec with Matchers {
  private val request = PasswordResetRequested("user@example.com", "request-id", TimeUtils.instantOf(2026, 1, 1, 12, 0))
  private val provider = new ContainerCoreResourcesProvider[IO]

  "The reset topic" should "carry the address, request ID and timestamp without logging the address" in {
    val topic = MessagingTopic.PasswordResetRequestedTopic
    val json = topic.jsonCodec(request)
    json.asObject.get.keys.toSet mustBe Set("email", "requestId", "requestedAt")
    topic.jsonCodec.decodeJson(json) mustBe Right(request)
    request.toString must not include request.email
  }

  private def check(config: PubsubConfiguration): IO[Unit] =
    PubSub.provider[IO](config).flatMap(_.pubSub[PasswordResetRequested]).use { broker =>
      for {
        _ <- broker.publishOne(request)
        received <- broker
          .subscribe("password-reset-emails")
          .evalMap { record =>
            broker.commit(List(record)).as(broker.extractValue(record))
          }
          .take(1)
          .compile
          .lastOrError
          .timeout(30.seconds)
        _ <- IO.delay(received mustBe request)
      } yield ()
    }

  it should "read a request published before the first Redis subscriber" in runIO {
    com.ruchij.core.external.containers.RedisContainer
      .create[IO]
      .use(config => check(PubsubConfiguration(PubsubType.Redis, None, Some(config), None)))
  }

  it should "read a request published before the first Kafka subscriber" in runIO {
    provider.kafkaConfiguration.use(config => check(PubsubConfiguration(PubsubType.Kafka, Some(config), None, None)))
  }
}
