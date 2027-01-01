package com.ruchij.batch.services.enrichment

import cats.effect.{Deferred, IO, Ref}
import cats.implicits.*
import cats.~>
import com.ruchij.batch.services.snapshots.VideoSnapshotService
import com.ruchij.core.config.StorageConfiguration
import com.ruchij.core.daos.resource.DoobieFileResourceDao
import com.ruchij.core.daos.resource.models.FileResource
import com.ruchij.core.daos.snapshot.DoobieSnapshotDao
import com.ruchij.core.daos.snapshot.models.Snapshot
import com.ruchij.core.daos.video.DoobieVideoDao
import com.ruchij.core.daos.video.models.Video
import com.ruchij.core.daos.videometadata.DoobieVideoMetadataDao
import com.ruchij.core.services.repository.InMemoryRepositoryService
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.test.PostgresTestDatabase
import com.ruchij.core.test.data.CoreTestData
import com.ruchij.core.types.TimeUtils
import doobie.ConnectionIO
import org.http4s.MediaType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Runs VideoEnrichmentServiceImpl against real DAOs, on PostgreSQL. */
class VideoEnrichmentServiceIntegrationSpec extends AnyFlatSpec with Matchers with PostgresTestDatabase {

  private val timestamp = TimeUtils.instantOf(2024, 5, 15, 10, 30)
  private val video = CoreTestData.YouTubeVideo
  private val videoId = video.videoMetadata.id

  private val oldSnapshots =
    (1 to 8).toList.map { index =>
      val path = s"/images/old-$index.jpeg"
      Snapshot(videoId, FileResource(s"old-$index", timestamp, path, MediaType.image.jpeg, 10L), index.seconds)
    }

  private val oldPaths = oldSnapshots.map(_.fileResource.path).toSet

  /** Writes a file for each snapshot, and runs `onSnapshot` with the number of the snapshot after writing it. */
  private class WritingVideoSnapshotService(
    files: ConcurrentHashMap[String, List[Byte]],
    count: Ref[IO, Int],
    onSnapshot: Int => IO[Unit]
  ) extends VideoSnapshotService[IO] {
    override def takeSnapshot(
      videoFileKey: String,
      videoTimestamp: FiniteDuration,
      snapshotDestination: String
    ): IO[FileResource] =
      IO.delay(files.put(snapshotDestination, List[Byte](1)))
        .productR(count.updateAndGet(_ + 1))
        .flatMap(onSnapshot)
        .as(FileResource(snapshotDestination, timestamp, snapshotDestination, MediaType.image.jpeg, 1L))
  }

  private class Fixture(
    val service: VideoEnrichmentServiceImpl[IO, ConnectionIO],
    files: ConcurrentHashMap[String, List[Byte]],
    transaction: ConnectionIO ~> IO
  ) {
    val snapshotPaths: IO[Set[String]] =
      transaction(DoobieSnapshotDao.findByVideo(videoId, None)).map(_.map(_.fileResource.path).toSet)

    val filePaths: IO[Set[String]] = IO.delay(files.keySet().asScala.toSet)

    val oldFileResources: IO[List[FileResource]] =
      transaction(oldSnapshots.flatTraverse(old => DoobieFileResourceDao.getById(old.fileResource.id).map(_.toList)))
  }

  private def insertVideo(video: Video, snapshots: List[Snapshot]): ConnectionIO[Unit] =
    for {
      _ <- DoobieFileResourceDao.insert(video.videoMetadata.thumbnail)
      _ <- DoobieVideoMetadataDao.insert(video.videoMetadata)
      _ <- DoobieFileResourceDao.insert(video.fileResource)
      _ <- DoobieVideoDao.insert(video.videoMetadata.id, video.fileResource.id, timestamp, 0.seconds)
      _ <- snapshots.traverse_ { snapshot =>
        DoobieFileResourceDao.insert(snapshot.fileResource).productR(DoobieSnapshotDao.insert(snapshot))
      }
    } yield (): Unit

  private def withFixture(snapshots: List[Snapshot], onSnapshot: Int => IO[Unit])(test: Fixture => IO[Unit]): IO[Unit] =
    transactor.use { transaction =>
      given (ConnectionIO ~> IO) = transaction

      val files = new ConcurrentHashMap[String, List[Byte]]()
      snapshots.foreach(snapshot => files.put(snapshot.fileResource.path, List[Byte](0)))

      for {
        _ <- transaction(insertVideo(video, snapshots))
        count <- Ref.of[IO, Int](0)
        service = new VideoEnrichmentServiceImpl[IO, ConnectionIO](
          new WritingVideoSnapshotService(files, count, onSnapshot),
          new InMemoryRepositoryService[IO](files),
          DoobieSnapshotDao,
          DoobieFileResourceDao,
          StorageConfiguration("/videos", "/images", List.empty)
        )
        _ <- test(new Fixture(service, files, transaction))
      } yield (): Unit
    }

  private def failAt(number: Int)(count: Int): IO[Unit] =
    IO.raiseWhen(count == number)(new RuntimeException("ffmpeg failed"))

  "videoSnapshots" should "replace the existing snapshots along with their files" in runIO {
    withFixture(oldSnapshots, _ => IO.unit) { fixture =>
      for {
        newSnapshots <- fixture.service.videoSnapshots(video)
        newPaths = newSnapshots.map(_.fileResource.path).toSet
        snapshotPaths <- fixture.snapshotPaths
        filePaths <- fixture.filePaths
        oldFileResources <- fixture.oldFileResources
        _ <- IO.delay {
          newPaths.size mustBe VideoEnrichmentService.SnapshotCount
          snapshotPaths mustBe newPaths
          filePaths mustBe newPaths
          oldFileResources mustBe empty
        }
      } yield (): Unit
    }
  }

  it should "keep the existing snapshots, and no new files, when a replacement cannot be taken" in runIO {
    withFixture(oldSnapshots, failAt(6)) { fixture =>
      for {
        result <- fixture.service.videoSnapshots(video).attempt
        snapshotPaths <- fixture.snapshotPaths
        filePaths <- fixture.filePaths
        _ <- IO.delay {
          result.left.map(_.getMessage) mustBe Left("ffmpeg failed")
          snapshotPaths mustBe oldPaths
          filePaths mustBe oldPaths
        }
      } yield (): Unit
    }
  }

  it should "keep the existing snapshots, and no new files, when it is canceled" in runIO {
    Deferred[IO, Unit].flatMap { reached =>
      withFixture(oldSnapshots, count => if (count == 6) reached.complete(()) *> IO.never else IO.unit) { fixture =>
        for {
          fiber <- fixture.service.videoSnapshots(video).start
          _ <- reached.get
          _ <- fiber.cancel
          snapshotPaths <- fixture.snapshotPaths
          filePaths <- fixture.filePaths
          _ <- IO.delay {
            snapshotPaths mustBe oldPaths
            filePaths mustBe oldPaths
          }
        } yield (): Unit
      }
    }
  }

  it should "keep the snapshots taken before a failure for a video without any" in runIO {
    withFixture(List.empty, failAt(6)) { fixture =>
      for {
        result <- fixture.service.videoSnapshots(video).attempt
        snapshotPaths <- fixture.snapshotPaths
        _ <- IO.delay {
          result.isLeft mustBe true
          snapshotPaths.size mustBe 5
        }
      } yield (): Unit
    }
  }
}
