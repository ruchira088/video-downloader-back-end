package com.ruchij.migration

import cats.effect.IO
import com.ruchij.core.external.CoreResourcesProvider
import com.ruchij.core.external.containers.PostgresContainer
import com.ruchij.core.test.IOSupport.runIO
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

// Lives in core rather than in migration-application, since the PostgreSQL container is defined in core's test sources
class MigrationAppSpec extends AnyFlatSpec with Matchers {

  "MigrationApp.migration" should "migrate a fresh database, and apply nothing when run again" in runIO {
    PostgresContainer.create[IO].use { databaseConfiguration =>
      val migrationServiceConfiguration = CoreResourcesProvider.migrationServiceConfiguration(databaseConfiguration)

      for {
        firstRun <- MigrationApp.migration[IO](migrationServiceConfiguration)
        secondRun <- MigrationApp.migration[IO](migrationServiceConfiguration)
      } yield {
        firstRun.success mustBe true
        firstRun.migrationsExecuted must be >= 1

        secondRun.success mustBe true
        secondRun.migrationsExecuted mustBe 0
      }
    }
  }
}
