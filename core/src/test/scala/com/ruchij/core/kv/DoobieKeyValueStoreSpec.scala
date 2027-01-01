package com.ruchij.core.kv

import cats.effect.{IO, Resource}
import cats.implicits.*
import cats.~>
import com.ruchij.core.daos.doobie.DoobieTransactor
import com.ruchij.core.daos.keyvalue.{DoobieKeyValueDao, KeyValueDao}
import com.ruchij.core.external.containers.PostgresContainer
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.types.Clock
import com.ruchij.migration.MigrationApp
import com.ruchij.migration.config.{AdminConfiguration, MigrationServiceConfiguration}
import doobie.ConnectionIO
import doobie.implicits.toSqlInterpolator
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*
import scala.language.postfixOps

class DoobieKeyValueStoreSpec extends AnyFlatSpec with Matchers {

  private val daoResource: Resource[IO, (KeyValueDao[ConnectionIO], ConnectionIO ~> IO)] =
    PostgresContainer
      .create[IO]
      .evalTap { dbConfig =>
        MigrationApp.migration[IO](MigrationServiceConfiguration(dbConfig, AdminConfiguration("dummy-hash"))).void
      }
      .flatMap { dbConfig =>
        DoobieTransactor.create[IO](dbConfig).map { transactor =>
          (DoobieKeyValueDao: KeyValueDao[ConnectionIO], transactor.trans: ConnectionIO ~> IO)
        }
      }

  private val resource: Resource[IO, DoobieKeyValueStore[IO, ConnectionIO]] =
    daoResource.map { case (keyValueDao, transaction) =>
      given tx: (ConnectionIO ~> IO) = transaction
      new DoobieKeyValueStore[IO, ConnectionIO](keyValueDao)
    }

  "put and get" should "store and retrieve a value" in runIO {
    resource.use { kvStore =>
      for {
        _ <- kvStore.put("test-key", "test-value", None)
        result <- kvStore.get[String, String]("test-key")
        _ <- IO.delay { result mustBe Some("test-value") }
      } yield ()
    }
  }

  "get" should "return None for a non-existent key" in runIO {
    resource.use { kvStore =>
      for {
        result <- kvStore.get[String, String]("missing-key")
        _ <- IO.delay { result mustBe None }
      } yield ()
    }
  }

  "put" should "upsert when the same key is inserted twice" in runIO {
    resource.use { kvStore =>
      for {
        _ <- kvStore.put("upsert-key", "value-1", None)
        _ <- kvStore.put("upsert-key", "value-2", None)
        result <- kvStore.get[String, String]("upsert-key")
        _ <- IO.delay { result mustBe Some("value-2") }
      } yield ()
    }
  }

  "put without TTL" should "persist the value indefinitely" in runIO {
    resource.use { kvStore =>
      for {
        _ <- kvStore.put("no-ttl-key", "persistent-value", None)
        _ <- IO.sleep(100 milliseconds)
        result <- kvStore.get[String, String]("no-ttl-key")
        _ <- IO.delay { result mustBe Some("persistent-value") }
      } yield ()
    }
  }

  "put with TTL" should "not return expired values" in runIO {
    resource.use { kvStore =>
      for {
        _ <- kvStore.put("ttl-key", "ttl-value", Some(1 millisecond))
        _ <- IO.sleep(50 milliseconds)
        result <- kvStore.get[String, String]("ttl-key")
        _ <- IO.delay { result mustBe None }
      } yield ()
    }
  }

  "remove" should "delete the key" in runIO {
    resource.use { kvStore =>
      for {
        _ <- kvStore.put("remove-key", "remove-value", None)
        _ <- kvStore.remove[String]("remove-key")
        result <- kvStore.get[String, String]("remove-key")
        _ <- IO.delay { result mustBe None }
      } yield ()
    }
  }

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

  "deleteExpiredKeys" should "remove expired entries and keep non-expired ones" in runIO {
    daoResource.use { case (keyValueDao, transaction) =>
      given tx: (ConnectionIO ~> IO) = transaction

      val kvStore = new DoobieKeyValueStore[IO, ConnectionIO](keyValueDao)

      for {
        _ <- kvStore.put("expired-key", "expired-value", Some(1 millisecond))
        _ <- kvStore.put("valid-key", "valid-value", None)
        _ <- IO.sleep(50 milliseconds)

        now <- Clock[IO].timestamp
        deleted <- tx(keyValueDao.deleteExpiredKeys(now))

        expiredResult <- kvStore.get[String, String]("expired-key")
        validResult <- kvStore.get[String, String]("valid-key")

        _ <- IO.delay {
          deleted mustBe 1
          expiredResult mustBe None
          validResult mustBe Some("valid-value")
        }
      } yield ()
    }
  }

  it should "return 0 when there are no expired keys" in runIO {
    daoResource.use { case (keyValueDao, transaction) =>
      given tx: (ConnectionIO ~> IO) = transaction

      val kvStore = new DoobieKeyValueStore[IO, ConnectionIO](keyValueDao)

      for {
        _ <- kvStore.put("permanent-key", "permanent-value", None)

        now <- Clock[IO].timestamp
        deleted <- tx(keyValueDao.deleteExpiredKeys(now))

        _ <- IO.delay { deleted mustBe 0 }
      } yield ()
    }
  }

  "DoobieKeyValueStore.create" should "purge expired entries in the background" in runIO {
    daoResource
      .flatMap { case (keyValueDao, transaction) =>
        given tx: (ConnectionIO ~> IO) = transaction

        DoobieKeyValueStore
          .create[IO, ConnectionIO](keyValueDao, 200 milliseconds)
          .map(kvStore => (kvStore, transaction))
      }
      .use { case (kvStore, transaction) =>
        val storedKeys: IO[List[String]] =
          transaction(sql"SELECT store_key FROM key_value_store ORDER BY store_key".query[String].to[List])

        for {
          _ <- kvStore.put("expiring-key", "expiring-value", Some(1 millisecond))
          _ <- kvStore.put("permanent-key", "permanent-value", None)
          _ <- kvStore.put("long-lived-key", "long-lived-value", Some(1 hour))

          // Waits for a purge to run, however late, rather than sleeping for a few purge intervals
          _ <- storedKeys
            .map(keys => !keys.contains("expiring-key"))
            .flatTap(purged => if (purged) IO.unit else IO.sleep(100 milliseconds))
            .iterateUntil(purged => purged)
            .timeout(30 seconds)
          keys <- storedKeys

          _ <- IO.delay {
            keys mustBe List("long-lived-key", "permanent-key")
          }
        } yield ()
      }
  }
}
