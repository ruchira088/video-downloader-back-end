package com.ruchij.core.kv

import cats.effect.{IO, Resource}
import cats.implicits.*
import com.ruchij.core.external.containers.RedisContainer
import com.ruchij.core.test.IOSupport.runIO
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*
import scala.language.postfixOps

class RedisKeyValueStoreSpec extends AnyFlatSpec with Matchers {

  private val resource: Resource[IO, RedisKeyValueStore[IO]] =
    RedisContainer.create[IO].flatMap(redisConfiguration => RedisKeyValueStore.create[IO](redisConfiguration))

  "take" should "return the value once" in runIO {
    resource.use { kvStore =>
      for {
        _ <- kvStore.put("take-key", "value", None)
        first <- kvStore.take[String, String]("take-key")
        second <- kvStore.take[String, String]("take-key")
      } yield {
        first mustBe Some("value")
        second mustBe None
      }
    }
  }

  it should "give the value to only one of many concurrent callers" in runIO {
    resource.use { kvStore =>
      for {
        _ <- kvStore.put("contended-key", "value", None)
        results <- List.fill(20)(kvStore.take[String, String]("contended-key")).parSequence
      } yield results.flatten mustBe List("value")
    }
  }

  it should "not return an expired value" in runIO {
    resource.use { kvStore =>
      for {
        _ <- kvStore.put("expired-take-key", "value", Some(1 millisecond))
        _ <- IO.sleep(50 milliseconds)
        result <- kvStore.take[String, String]("expired-take-key")
      } yield result mustBe None
    }
  }

  it should "return None for a value that cannot be decoded" in runIO {
    resource.use { kvStore =>
      for {
        _ <- kvStore.put("undecodable-key", "not a number", None)
        result <- kvStore.take[String, Long]("undecodable-key")
        remaining <- kvStore.get[String, String]("undecodable-key")
      } yield {
        result mustBe None
        remaining mustBe None
      }
    }
  }
}
