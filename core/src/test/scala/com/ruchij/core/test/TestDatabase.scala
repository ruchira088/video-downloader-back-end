package com.ruchij.core.test

import cats.effect.unsafe.implicits.global
import cats.effect.{IO, Resource}
import cats.~>
import com.ruchij.core.daos.doobie.DoobieTransactor
import com.ruchij.core.external.containers.PostgresContainer
import com.ruchij.migration.config.DatabaseConfiguration
import doobie.ConnectionIO
import org.scalatest.{BeforeAndAfterAll, Suite}

/** Gives each test of a DAO spec a fresh, migrated database, which [[PostgresTestDatabase]] provides. */
trait TestDatabase { this: Suite =>
  protected def transactor: Resource[IO, ConnectionIO ~> IO]
}

/** Starts one PostgreSQL container for the suite, and copies a migrated database in it for each test. */
trait PostgresTestDatabase extends TestDatabase with BeforeAndAfterAll { this: Suite =>
  private var databasesAndRelease: (Resource[IO, DatabaseConfiguration], IO[Unit]) = scala.compiletime.uninitialized

  override protected def beforeAll(): Unit = {
    databasesAndRelease = PostgresContainer.migratedDatabases[IO].allocated.unsafeRunSync()
    super.beforeAll()
  }

  override protected def afterAll(): Unit =
    try super.afterAll()
    finally Option(databasesAndRelease).foreach { case (_, release) => release.unsafeRunSync() }

  override protected def transactor: Resource[IO, ConnectionIO ~> IO] =
    databasesAndRelease._1.flatMap(DoobieTransactor.create[IO]).map(_.trans)
}
