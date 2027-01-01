package com.ruchij.batch.services.detection

import cats.effect.IO
import cats.implicits.*
import cats.~>
import com.ruchij.batch.services.video.BatchVideoService
import com.ruchij.core.daos.duplicate.DoobieDuplicateVideoDao
import com.ruchij.core.daos.duplicate.models.DuplicateVideo
import com.ruchij.core.daos.hash.DoobieVideoPerceptualHashDao
import com.ruchij.core.daos.hash.models.VideoPerceptualHash
import com.ruchij.core.daos.permission.DoobieVideoPermissionDao
import com.ruchij.core.daos.resource.DoobieFileResourceDao
import com.ruchij.core.daos.snapshot.DoobieSnapshotDao
import com.ruchij.core.daos.video.DoobieVideoDao
import com.ruchij.core.daos.videometadata.DoobieVideoMetadataDao
import com.ruchij.core.services.hashing.PerceptualHashingService
import com.ruchij.core.services.repository.RepositoryService
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.test.PostgresTestDatabase
import com.ruchij.core.test.data.DataGenerators
import com.ruchij.core.types.TimeUtils
import doobie.ConnectionIO
import fs2.Stream
import org.http4s.Uri
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*

/** Runs BatchDuplicateDetectionServiceImpl against real DAOs, on PostgreSQL. */
class BatchDuplicateDetectionServiceIntegrationSpec
    extends AnyFlatSpec
    with Matchers
    with MockFactory
    with PostgresTestDatabase {

  private val timestamp = TimeUtils.instantOf(2024, 5, 15, 10, 30)
  private val duration = 100.seconds

  // Hashes are alike when they are equal
  private val perceptualHashingService = new PerceptualHashingService[IO] {
    override def hashImage(image: Stream[IO, Byte]): IO[BigInt] = IO.pure(BigInt(0))
    override def compareHashes(hashA: BigInt, hashB: BigInt): IO[Double] = IO.pure(if (hashA == hashB) 0.0 else 1.0)
  }

  /** The videos have no snapshots, so they are never safe to delete, and stay in their groups for a user to review. */
  private def createService(using ConnectionIO ~> IO): BatchDuplicateDetectionServiceImpl[IO, ConnectionIO] =
    new BatchDuplicateDetectionServiceImpl[IO, ConnectionIO](
      perceptualHashingService,
      mock[RepositoryService[IO]],
      DoobieVideoPerceptualHashDao,
      DoobieDuplicateVideoDao,
      DoobieSnapshotDao,
      DoobieVideoDao,
      DoobieVideoPermissionDao,
      mock[BatchVideoService[IO]]
    )

  private def insertVideo(videoId: String, hash: BigInt)(using transaction: ConnectionIO ~> IO): IO[Unit] =
    DataGenerators.videoMetadata[IO].generate.flatMap { generated =>
      val metadata =
        generated.copy(id = videoId, url = Uri.unsafeFromString(s"https://example.com/$videoId"), duration = duration)
      val videoFile = metadata.thumbnail.copy(id = s"$videoId-file", path = s"/videos/$videoId.mp4")

      transaction {
        for {
          _ <- DoobieFileResourceDao.insert(metadata.thumbnail)
          _ <- DoobieVideoMetadataDao.insert(metadata)
          _ <- DoobieFileResourceDao.insert(videoFile)
          _ <- DoobieVideoDao.insert(videoId, videoFile.id, timestamp, 0.seconds)
          _ <- DoobieVideoPerceptualHashDao
            .insert(VideoPerceptualHash(videoId, timestamp, duration, hash, 1.second))
        } yield (): Unit
      }
    }

  private def insertGroup(groupId: String, videoIds: String*)(using transaction: ConnectionIO ~> IO): IO[Unit] =
    transaction {
      videoIds.toList.traverse_ { videoId =>
        DoobieDuplicateVideoDao.insert(DuplicateVideo(videoId, groupId, timestamp))
      }
    }

  private def groups(using transaction: ConnectionIO ~> IO): IO[Map[String, Set[String]]] =
    transaction(DoobieDuplicateVideoDao.getAll(0, 100))
      .map(_.groupMap(_.duplicateGroupId)(_.videoId).view.mapValues(_.toSet).toMap)

  "run" should "merge existing groups once a video links them" in runIO {
    transactor.use { transaction =>
      given (ConnectionIO ~> IO) = transaction

      for {
        _ <- List("a", "b", "c", "d", "e").traverse_(insertVideo(_, BigInt(1)))
        // The groups from before video e, which is like the videos of both, was downloaded
        _ <- insertGroup("a", "a", "d")
        _ <- insertGroup("b", "b", "c")

        _ <- createService.run
        updatedGroups <- groups
      } yield updatedGroups mustBe Map("a" -> Set("a", "b", "c", "d", "e"))
    }
  }

  it should "move a video to its new group, leaving the rest of its old group for review" in runIO {
    transactor.use { transaction =>
      given (ConnectionIO ~> IO) = transaction

      for {
        _ <- List("a", "b", "c").traverse_(insertVideo(_, BigInt(1)))
        _ <- List("x", "y").traverse_(insertVideo(_, BigInt(2)))
        _ <- insertGroup("a", "a", "b")
        _ <- insertGroup("c", "c", "x", "y")

        _ <- createService.run
        updatedGroups <- groups
      } yield updatedGroups mustBe Map("a" -> Set("a", "b", "c"), "x" -> Set("x", "y"))
    }
  }
}
