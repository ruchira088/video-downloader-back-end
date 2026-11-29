package com.ruchij.core.daos.doobie

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import com.ruchij.core.daos.scheduling.models.SchedulingStatus
import com.ruchij.core.daos.videometadata.models.VideoSite
import com.ruchij.core.external.containers.PostgresContainer
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.migration.config.DatabaseConfiguration
import doobie.implicits.*
import org.http4s.{MediaType, Uri}
import java.time.Instant
import com.ruchij.core.types.TimeUtils
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.nio.file.{Path, Paths}
import scala.concurrent.duration.*

class DoobieCustomMappingsSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll {

  import DoobieCustomMappings.given

  // One container for the suite: every test creates tables of its own
  private var dbConfigAndRelease: (DatabaseConfiguration, IO[Unit]) = scala.compiletime.uninitialized

  private def dbConfig: DatabaseConfiguration = dbConfigAndRelease._1

  override protected def beforeAll(): Unit = {
    dbConfigAndRelease = PostgresContainer.create[IO].allocated.unsafeRunSync()
    super.beforeAll()
  }

  override protected def afterAll(): Unit =
    try super.afterAll()
    finally Option(dbConfigAndRelease).foreach { case (_, release) => release.unsafeRunSync() }

  "videoSitePut and videoSiteGet" should "round-trip VideoSite values" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      val testVideoSite: VideoSite = VideoSite.YTDownloaderSite("youtube")
      for {
        _ <- sql"CREATE TABLE video_site_test (site VARCHAR(255))".update.run.transact(transactor)
        _ <- sql"INSERT INTO video_site_test VALUES (${testVideoSite: VideoSite})".update.run.transact(transactor)
        result <- sql"SELECT site FROM video_site_test".query[VideoSite].unique.transact(transactor)
      } yield {
        result.name mustBe testVideoSite.name
      }
    }
  }

  "enumPut and enumGet" should "round-trip enum values" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      for {
        _ <- sql"CREATE TABLE enum_test (status VARCHAR(255))".update.run.transact(transactor)
        _ <- sql"INSERT INTO enum_test VALUES (${SchedulingStatus.Completed: SchedulingStatus})".update.run
          .transact(transactor)
        result <- sql"SELECT status FROM enum_test".query[SchedulingStatus].unique.transact(transactor)
      } yield {
        result mustBe SchedulingStatus.Completed
      }
    }
  }

  // Round trips cannot detect a coordinated change to both directions, so the values stored by an earlier
  // release are checked directly
  "enumPut" should "store an enum value as its name" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      for {
        _ <- sql"CREATE TABLE enum_raw_test (status VARCHAR(255))".update.run.transact(transactor)
        _ <- sql"INSERT INTO enum_raw_test VALUES (${SchedulingStatus.Completed: SchedulingStatus})".update.run
          .transact(transactor)
        stored <- sql"SELECT status FROM enum_raw_test".query[String].unique.transact(transactor)
        _ <- sql"INSERT INTO enum_raw_test VALUES ('WorkersPaused')".update.run.transact(transactor)
        parsed <- sql"SELECT status FROM enum_raw_test WHERE status <> 'Completed'"
          .query[SchedulingStatus]
          .unique
          .transact(transactor)
      } yield {
        stored mustBe "Completed"
        parsed mustBe SchedulingStatus.WorkersPaused
      }
    }
  }

  "finiteDurationPut" should "store a FiniteDuration as milliseconds" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      for {
        _ <- sql"CREATE TABLE duration_raw_test (duration BIGINT)".update.run.transact(transactor)
        _ <- sql"INSERT INTO duration_raw_test VALUES (${5.seconds: FiniteDuration})".update.run.transact(transactor)
        stored <- sql"SELECT duration FROM duration_raw_test".query[Long].unique.transact(transactor)
        _ <- sql"INSERT INTO duration_raw_test VALUES (90000)".update.run.transact(transactor)
        parsed <- sql"SELECT duration FROM duration_raw_test WHERE duration = 90000"
          .query[FiniteDuration]
          .unique
          .transact(transactor)
      } yield {
        stored mustBe 5000
        parsed mustBe 90.seconds
      }
    }
  }

  "uriPut and uriGet" should "round-trip Uri values" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      val testUri = Uri.unsafeFromString("https://example.com/path?query=value")
      for {
        _ <- sql"CREATE TABLE uri_test (uri VARCHAR(255))".update.run.transact(transactor)
        _ <- sql"INSERT INTO uri_test VALUES (${testUri: Uri})".update.run.transact(transactor)
        result <- sql"SELECT uri FROM uri_test".query[Uri].unique.transact(transactor)
      } yield {
        result mustBe testUri
      }
    }
  }

  "finiteDurationPut and finiteDurationGet" should "round-trip FiniteDuration values" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      val testDuration = 5.seconds
      for {
        _ <- sql"CREATE TABLE duration_test (duration BIGINT)".update.run.transact(transactor)
        _ <- sql"INSERT INTO duration_test VALUES (${testDuration: FiniteDuration})".update.run.transact(transactor)
        result <- sql"SELECT duration FROM duration_test".query[FiniteDuration].unique.transact(transactor)
      } yield {
        result mustBe testDuration
      }
    }
  }

  "instantPut and instantGet" should "round-trip Instant values" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      val testInstant = TimeUtils.instantOf(2024, 1, 15, 10, 30)
      for {
        _ <- sql"CREATE TABLE datetime_test (dt TIMESTAMP)".update.run.transact(transactor)
        _ <- sql"INSERT INTO datetime_test VALUES (${testInstant: Instant})".update.run.transact(transactor)
        result <- sql"SELECT dt FROM datetime_test".query[Instant].unique.transact(transactor)
      } yield {
        result.toEpochMilli mustBe testInstant.toEpochMilli
      }
    }
  }

  "pathPut and pathGet" should "round-trip Path values" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      val testPath = Paths.get("/tmp/test/file.txt")
      for {
        _ <- sql"CREATE TABLE path_test (path VARCHAR(255))".update.run.transact(transactor)
        _ <- sql"INSERT INTO path_test VALUES (${testPath: Path})".update.run.transact(transactor)
        result <- sql"SELECT path FROM path_test".query[Path].unique.transact(transactor)
      } yield {
        result mustBe testPath.toAbsolutePath
      }
    }
  }

  "mediaTypePut and mediaTypeGet" should "round-trip MediaType values" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      val testMediaType = MediaType.video.mp4
      for {
        _ <- sql"CREATE TABLE media_type_test (media_type VARCHAR(255))".update.run.transact(transactor)
        _ <- sql"INSERT INTO media_type_test VALUES (${testMediaType: MediaType})".update.run.transact(transactor)
        result <- sql"SELECT media_type FROM media_type_test".query[MediaType].unique.transact(transactor)
      } yield {
        result mustBe testMediaType
      }
    }
  }

  "enumGet" should "fail for invalid enum value" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      for {
        _ <- sql"CREATE TABLE enum_error_test (status VARCHAR(255))".update.run.transact(transactor)
        _ <- sql"INSERT INTO enum_error_test VALUES ('invalid-status')".update.run.transact(transactor)
        result <- sql"SELECT status FROM enum_error_test".query[SchedulingStatus].unique.transact(transactor).attempt
      } yield {
        result.isLeft mustBe true
      }
    }
  }

  "uriGet" should "fail for invalid URI" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      for {
        _ <- sql"CREATE TABLE uri_error_test (uri VARCHAR(255))".update.run.transact(transactor)
        _ <- sql"INSERT INTO uri_error_test VALUES ('not a valid uri with spaces and ::: stuff')".update.run
          .transact(transactor)
        result <- sql"SELECT uri FROM uri_error_test".query[Uri].unique.transact(transactor).attempt
      } yield {
        result.isLeft mustBe true
      }
    }
  }

  "mediaTypeGet" should "fail for invalid media type" in runIO {
    DoobieTransactor.create[IO](dbConfig).use { transactor =>
      for {
        _ <- sql"CREATE TABLE media_error_test (media_type VARCHAR(255))".update.run.transact(transactor)
        _ <- sql"INSERT INTO media_error_test VALUES ('not/a/valid/media/type')".update.run.transact(transactor)
        result <- sql"SELECT media_type FROM media_error_test".query[MediaType].unique.transact(transactor).attempt
      } yield {
        result.isLeft mustBe true
      }
    }
  }
}
