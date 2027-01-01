package com.ruchij.core.monitoring.metrics

import cats.effect.{IO, Resource}
import cats.~>
import com.ruchij.core.kv.KeyValueStore
import com.ruchij.core.kv.codecs.KVDecoder.given
import com.ruchij.core.kv.codecs.KVEncoder.given
import com.ruchij.core.kv.codecs.{KVDecoder, KVEncoder}
import com.ruchij.core.messaging.inmemory.Fs2PubSub
import com.ruchij.core.messaging.models.VideoWatchMetric
import com.ruchij.core.messaging.{MessagingTopic, PubSub, PubSubProvider}
import com.ruchij.core.services.cli.CliCommandRunner
import com.ruchij.core.test.IOSupport.{error, runIO}
import doobie.ConnectionIO
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.http4s.client.Client
import org.http4s.implicits.*
import org.http4s.{Response, Status}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.time.Instant
import scala.concurrent.duration.*

class MeteredDecoratorsSpec extends AnyFlatSpec with Matchers {
  private class Fixture {
    val registry = new SimpleMeterRegistry()
    val metrics: Metrics[IO] = new MicrometerMetrics[IO](registry)

    def timed(name: String, tags: String*): Long = registry.get(name).tags(tags*).timer().count()
    def counted(name: String, tags: String*): Double = registry.get(name).tags(tags*).counter().count()
  }

  "MeteredTransaction" should "time the transactions of a component" in runIO {
    val fixture = new Fixture
    import fixture.*

    val identityTransaction = new (IO ~> IO) { override def apply[A](fa: IO[A]): IO[A] = fa }
    val transaction = MeteredTransaction(metrics, "authentication", identityTransaction)

    for {
      result <- transaction(IO.pure(1))
      _ <- transaction(IO.raiseError[Int](new RuntimeException("failure"))).error
    } yield {
      result mustBe 1
      timed("db.transaction", "component", "authentication", "outcome", "success") mustBe 1
      timed("db.transaction", "component", "authentication", "outcome", "error") mustBe 1
    }
  }

  "MeteredKeyValueStore" should "time each operation of a key space" in runIO {
    val fixture = new Fixture
    import fixture.*

    val stub = new KeyValueStore[IO] {
      override type InsertionResult = String
      override type DeletionResult = Unit

      override def get[K: KVEncoder[IO, *], V: KVDecoder[IO, *]](key: K): IO[Option[V]] =
        KVDecoder[IO, V].decode("value").map(Some.apply)

      override def put[K: KVEncoder[IO, *], V: KVEncoder[IO, *]](
        key: K,
        value: V,
        maybeTtl: Option[FiniteDuration]
      ): IO[String] = IO.pure(s"ttl=$maybeTtl")

      override def take[K: KVEncoder[IO, *], V: KVDecoder[IO, *]](key: K): IO[Option[V]] =
        KVDecoder[IO, V].decode("taken").map(Some.apply)

      override def remove[K: KVEncoder[IO, *]](key: K): IO[Unit] = IO.unit
    }

    val keyValueStore = new MeteredKeyValueStore[IO](metrics, "sessions", stub)

    for {
      value <- keyValueStore.get[String, String]("key")
      insertion <- keyValueStore.put[String, String]("key", "value", Some(1.second))
      taken <- keyValueStore.take[String, String]("key")
      _ <- keyValueStore.remove[String]("key")
    } yield {
      value mustBe Some("value")
      taken mustBe Some("taken")
      insertion.toString mustBe "ttl=Some(1 second)"
      List("get", "put", "take", "remove").foreach { operation =>
        timed("kv.operation", "key.space", "sessions", "operation", operation, "outcome", "success") mustBe 1
      }
    }
  }

  "MeteredClient" should "time requests by response status, and failed requests" in runIO {
    val fixture = new Fixture
    import fixture.*

    val client = MeteredClient[IO](
      metrics,
      "proxied",
      Client[IO] { request =>
        if (request.uri.path.renderString == "/fail") Resource.eval(IO.raiseError(new RuntimeException("failure")))
        else Resource.pure(Response[IO](Status.NotFound))
      }
    )

    for {
      status <- client.statusFromUri(uri"http://localhost/missing")
      throwable <- client.statusFromUri(uri"http://localhost/fail").error
    } yield {
      status mustBe Status.NotFound
      throwable.getMessage mustBe "failure"
      timed("http.client.requests", "client", "proxied", "method", "GET", "status", "404") mustBe 1
      timed("http.client.requests", "client", "proxied", "method", "GET", "status", "error") mustBe 1
    }
  }

  "MeteredCliCommandRunner" should "time commands by program, without its path or arguments" in runIO {
    val fixture = new Fixture
    import fixture.*

    val stub = new CliCommandRunner[IO] {
      override def run(arguments: List[String]): fs2.Stream[IO, String] = fs2.Stream.emits(arguments)
    }

    new MeteredCliCommandRunner[IO](metrics, stub).run(List("/usr/bin/ffmpeg", "-i")).compile.toList.map { lines =>
      lines mustBe List("/usr/bin/ffmpeg", "-i")
      timed("cli.command", "program", "ffmpeg", "outcome", "success") mustBe 1
    }
  }

  "MeteredPubSubProvider" should "time publishes and count published and consumed messages by topic" in runIO {
    val fixture = new Fixture
    import fixture.*

    val message = VideoWatchMetric("user-id", "video-id", 0, 10, Instant.EPOCH)

    for {
      inMemory <- Fs2PubSub[IO, VideoWatchMetric]
      provider = new MeteredPubSubProvider[IO](
        metrics,
        new PubSubProvider[IO] {
          override def pubSub[A: MessagingTopic]: Resource[IO, PubSub[IO, A]] =
            Resource.pure(inMemory.asInstanceOf[PubSub[IO, A]])
          override def connectivityCheck: Resource[IO, IO[Unit]] = Resource.pure(IO.unit)
          override val messageTransaction: Option[ConnectionIO ~> IO] = None
        }
      )
      received <- provider.pubSub[VideoWatchMetric].use { pubSub =>
        pubSub
          .subscribe("group")
          .map(pubSub.extractValue)
          .take(3)
          .concurrently {
            fs2.Stream.sleep_[IO](200.millis) ++
              fs2.Stream.exec(pubSub.publishOne(message)) ++
              fs2.Stream.emits(List(message, message)).through(pubSub.publish)
          }
          .compile
          .toList
      }
    } yield {
      received mustBe List(message, message, message)
      timed("messaging.publish", "topic", "video-watch-metric", "outcome", "success") mustBe 1
      counted("messaging.messages", "topic", "video-watch-metric", "direction", "published") mustBe 3
      counted("messaging.messages", "topic", "video-watch-metric", "direction", "consumed") mustBe 3
    }
  }
}
