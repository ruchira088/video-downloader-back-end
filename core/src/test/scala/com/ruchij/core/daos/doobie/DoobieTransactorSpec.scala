package com.ruchij.core.daos.doobie

import cats.effect.IO
import com.ruchij.core.external.containers.PostgresContainer
import com.ruchij.core.monitoring.metrics.MicrometerMetrics
import com.ruchij.core.test.IOSupport.runIO
import doobie.implicits.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

class DoobieTransactorSpec extends AnyFlatSpec with Matchers {

  "DoobieTransactor.create" should "create a working transactor for a PostgreSQL database" in runIO {
    PostgresContainer.create[IO].flatMap(configuration => DoobieTransactor.create[IO](configuration)).use {
      transactor =>
        for {
          selected <- sql"SELECT 1".query[Int].unique.transact(transactor)
          _ <- sql"CREATE TABLE test_table (id INT, name VARCHAR(255))".update.run.transact(transactor)
          _ <- sql"INSERT INTO test_table VALUES (1, 'test')".update.run.transact(transactor)
          count <- sql"SELECT COUNT(*) FROM test_table".query[Int].unique.transact(transactor)
        } yield {
          selected mustBe 1
          count mustBe 1
        }
    }
  }

  it should "report the metrics of its connection pool" in runIO {
    val registry = new SimpleMeterRegistry()

    PostgresContainer
      .create[IO]
      .flatMap(configuration => DoobieTransactor.create[IO](configuration, new MicrometerMetrics[IO](registry)))
      .use { transactor =>
        sql"SELECT 1".query[Int].unique.transact(transactor).map { selected =>
          selected mustBe 1
          registry.get("hikaricp.connections.acquire").timer().count() must be >= 1L
          registry.get("hikaricp.connections.max").gauge().value() must be > 0d
        }
      }
  }
}
