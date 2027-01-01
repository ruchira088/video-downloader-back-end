package com.ruchij.core.messaging

import cats.effect.testkit.TestControl
import cats.effect.{IO, Ref}
import cats.implicits.*
import com.ruchij.core.test.IOSupport.runIO
import fs2.{Pipe, Stream}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*

class BackgroundPublisherSpec extends AnyFlatSpec with Matchers {

  private class StubPublisher(published: Ref[IO, List[Int]], beforePublish: Int => IO[Unit])
      extends Publisher[IO, Int] {
    override val publish: Pipe[IO, Int, Unit] = _.evalMap(publishOne)

    override def publishOne(input: Int): IO[Unit] = beforePublish(input).productR(published.update(_ :+ input))
  }

  /** Returns the messages that were published by the time the background publisher was released */
  private def publishedMessages(maxQueued: Int = 1000, beforePublish: Int => IO[Unit] = _ => IO.unit)(
    use: Publisher[IO, Int] => IO[Any]
  ): IO[List[Int]] =
    TestControl.executeEmbed {
      Ref.of[IO, List[Int]](List.empty).flatMap { published =>
        BackgroundPublisher
          .create[IO, Int](new StubPublisher(published, beforePublish), maxQueued, shutdownTimeout = 5.seconds)
          .use(use)
          .productR(published.get)
      }
    }

  "BackgroundPublisher" should "publish the messages in order" in runIO {
    publishedMessages() { publisher =>
      publisher.publishOne(1) *> Stream(2, 3).through(publisher.publish).compile.drain
    }.map(_ mustBe List(1, 2, 3))
  }

  it should "not make the caller wait, and publish the queued messages before it is released" in runIO {
    publishedMessages(beforePublish = _ => IO.sleep(1.second)) { publisher =>
      List(1, 2, 3).traverse_(publisher.publishOne).timed.map { case (duration, _) => duration mustBe 0.seconds }
    }.map(_ mustBe List(1, 2, 3))
  }

  it should "keep publishing after a message fails to publish" in runIO {
    publishedMessages(beforePublish =
      message => IO.raiseError(new RuntimeException("Broker is unavailable")).whenA(message == 1)
    ) { publisher =>
      List(1, 2).traverse_(publisher.publishOne)
    }.map(_ mustBe List(2))
  }

  it should "drop messages instead of waiting when the queue is full" in runIO {
    publishedMessages(maxQueued = 2, beforePublish = _ => IO.sleep(1.second)) { publisher =>
      // The first message is being published while the others arrive
      publisher.publishOne(1) *> IO.sleep(100.millis) *> List(2, 3, 4).traverse_(publisher.publishOne)
    }.map(_ mustBe List(1, 2, 3))
  }

  it should "give up on the queued messages when they cannot be published in time during the release" in runIO {
    // Like fs2-kafka's send, which cannot be cancelled while it waits for the brokers
    publishedMessages(beforePublish = _ => IO.sleep(1.minute).uncancelable) { publisher =>
      publisher.publishOne(1)
    }.map(_ mustBe empty)
  }

  it should "ignore messages after it has been released" in runIO {
    TestControl.executeEmbed {
      for {
        published <- Ref.of[IO, List[Int]](List.empty)
        publisher <- BackgroundPublisher
          .create[IO, Int](new StubPublisher(published, _ => IO.unit))
          .use(IO.pure)
        _ <- publisher.publishOne(1)
        messages <- published.get
      } yield messages mustBe empty
    }
  }
}
