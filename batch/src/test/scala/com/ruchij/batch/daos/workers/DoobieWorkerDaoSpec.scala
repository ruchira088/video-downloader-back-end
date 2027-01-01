package com.ruchij.batch.daos.workers

import cats.effect.IO
import cats.~>
import com.ruchij.batch.daos.workers.models.Worker
import com.ruchij.core.daos.doobie.DoobieCustomMappings.given
import com.ruchij.core.daos.resource.DoobieFileResourceDao
import com.ruchij.core.daos.resource.models.FileResource
import com.ruchij.core.daos.scheduling.DoobieSchedulingDao
import com.ruchij.core.daos.scheduling.models.SchedulingStatus
import com.ruchij.core.daos.videometadata.DoobieVideoMetadataDao
import com.ruchij.core.daos.videometadata.models.{CustomVideoSite, VideoMetadata}
import com.ruchij.core.daos.workers.models.WorkerStatus
import com.ruchij.core.test.{PostgresTestDatabase, TestDatabase}
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.types.Clock
import doobie.ConnectionIO
import doobie.implicits.*
import org.http4s.MediaType
import org.http4s.implicits.*
import java.time.Instant
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*

class PostgresDoobieWorkerDaoSpec extends DoobieWorkerDaoSpec with PostgresTestDatabase

abstract class DoobieWorkerDaoSpec extends AnyFlatSpec with Matchers with OptionValues with TestDatabase {

  case class TestFixture(
    workerDao: DoobieWorkerDao,
    schedulingDao: DoobieSchedulingDao.type,
    transaction: ConnectionIO ~> IO,
    timestamp: Instant
  )

  private def insertScheduledVideo(
    videoId: String,
    timestamp: Instant,
    status: SchedulingStatus = SchedulingStatus.Queued
  ): ConnectionIO[Int] = {
    val thumbnailResource =
      FileResource(s"thumb-$videoId", timestamp, s"/thumbnails/$videoId.jpg", MediaType.image.jpeg, 1000)
    val videoMetadata = VideoMetadata(
      uri"https://example.com/video",
      videoId,
      CustomVideoSite.SpankBang,
      s"Test Video $videoId",
      5.minutes,
      50000,
      thumbnailResource
    )

    for {
      _ <- DoobieFileResourceDao.insert(thumbnailResource)
      _ <- DoobieVideoMetadataDao.insert(videoMetadata)
      result <- sql"""
        INSERT INTO scheduled_video (scheduled_at, last_updated_at, status, downloaded_bytes, video_metadata_id, completed_at)
          VALUES ($timestamp, $timestamp, $status, 0, $videoId, NULL)
      """.update.run
    } yield result
  }

  def runTest(testFn: TestFixture => IO[Unit]): Unit =
    runIO {
      transactor.use { transaction =>
        for {
          timestamp <- Clock[IO].timestamp
          schedulingDao = DoobieSchedulingDao
          workerDao = new DoobieWorkerDao(schedulingDao)
          result <- testFn(TestFixture(workerDao, schedulingDao, transaction, timestamp))
        } yield result
      }
    }

  "insert and getById" should "insert and retrieve a worker" in runTest { fixture =>
    val worker = Worker("worker-01", WorkerStatus.Available, None, None, None, None)

    for {
      insertResult <- fixture.transaction(fixture.workerDao.insert(worker))
      _ <- IO.delay { insertResult mustBe 1 }

      maybeWorker <- fixture.transaction(fixture.workerDao.getById("worker-01"))
      _ <- IO.delay {
        maybeWorker mustBe defined
        maybeWorker.value.id mustBe "worker-01"
        maybeWorker.value.status mustBe WorkerStatus.Available
        maybeWorker.value.scheduledVideoDownload mustBe None
      }
    } yield ()
  }

  it should "return None for non-existent worker" in runTest { fixture =>
    for {
      maybeWorker <- fixture.transaction(fixture.workerDao.getById("non-existent"))
      _ <- IO.delay { maybeWorker mustBe None }
    } yield ()
  }

  "all" should "return all workers" in runTest { fixture =>
    val worker1 = Worker("worker-01", WorkerStatus.Available, None, None, None, None)
    val worker2 = Worker("worker-02", WorkerStatus.Paused, None, None, None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker1))
      _ <- fixture.transaction(fixture.workerDao.insert(worker2))

      workers <- fixture.transaction(fixture.workerDao.all)
      _ <- IO.delay {
        workers.size mustBe 2
        workers.map(_.id).toSet mustBe Set("worker-01", "worker-02")
      }
    } yield ()
  }

  it should "return empty sequence when no workers exist" in runTest { fixture =>
    for {
      workers <- fixture.transaction(fixture.workerDao.all)
      _ <- IO.delay { workers mustBe empty }
    } yield ()
  }

  "setStatus" should "update worker status" in runTest { fixture =>
    val worker = Worker("worker-01", WorkerStatus.Available, None, None, None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker))
      updateResult <- fixture.transaction(fixture.workerDao.setStatus("worker-01", WorkerStatus.Paused))
      _ <- IO.delay { updateResult mustBe 1 }

      maybeWorker <- fixture.transaction(fixture.workerDao.getById("worker-01"))
      _ <- IO.delay {
        maybeWorker.value.status mustBe WorkerStatus.Paused
      }
    } yield ()
  }

  "restoreDeletedWorker" should "let a worker that was deleted during a download take tasks again" in runTest {
    fixture =>
      val dao = fixture.workerDao
      val timestamp = fixture.timestamp

      fixture
        .transaction {
          for {
            _ <- insertScheduledVideo("video-01", timestamp, SchedulingStatus.Acquired)
            _ <- dao.insert(Worker("worker-01", WorkerStatus.Available, None, None, None, None))
            _ <- dao.reserveWorker("worker-01", "old-owner", timestamp)
            _ <- dao.assignTask("worker-01", "video-01", "old-owner", timestamp)
            _ <- dao.setStatus("worker-01", WorkerStatus.Deleted)

            restored <- dao.restoreDeletedWorker("worker-01")
            worker <- dao.getById("worker-01")
            _ <- fixture.schedulingDao.updateSchedulingStatusById("video-01", SchedulingStatus.Acquired, timestamp)
            _ <- dao.reserveWorker("worker-01", "new-owner", timestamp)
            assigned <- dao.assignTask("worker-01", "video-01", "new-owner", timestamp)
          } yield (restored, worker, assigned)
        }
        .flatMap { case (restored, worker, assigned) =>
          IO.delay {
            restored mustBe 1
            worker.value mustBe Worker("worker-01", WorkerStatus.Available, None, None, None, None)
            assigned.value.owner mustBe Some("new-owner")
            assigned.value.scheduledVideoDownload.value.videoMetadata.id mustBe "video-01"
          }
        }
  }

  it should "leave workers that are not deleted alone" in runTest { fixture =>
    val paused = Worker("worker-01", WorkerStatus.Paused, None, None, None, None)

    fixture
      .transaction {
        fixture.workerDao
          .insert(paused)
          .flatMap(_ => fixture.workerDao.restoreDeletedWorker("worker-01"))
          .flatMap(restored => fixture.workerDao.getById("worker-01").map(restored -> _))
      }
      .flatMap { case (restored, worker) =>
        IO.delay {
          restored mustBe 0
          worker.value mustBe paused
        }
      }
  }

  "idleWorker" should "return an available worker" in runTest { fixture =>
    val worker1 = Worker("worker-01", WorkerStatus.Paused, None, None, None, None)
    val worker2 = Worker("worker-02", WorkerStatus.Available, None, None, None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker1))
      _ <- fixture.transaction(fixture.workerDao.insert(worker2))

      maybeIdleWorker <- fixture.transaction(fixture.workerDao.idleWorker)
      _ <- IO.delay {
        maybeIdleWorker mustBe defined
        maybeIdleWorker.value.id mustBe "worker-02"
        maybeIdleWorker.value.status mustBe WorkerStatus.Available
      }
    } yield ()
  }

  it should "return None when no available workers" in runTest { fixture =>
    val worker = Worker("worker-01", WorkerStatus.Paused, None, None, None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker))

      maybeIdleWorker <- fixture.transaction(fixture.workerDao.idleWorker)
      _ <- IO.delay { maybeIdleWorker mustBe None }
    } yield ()
  }

  "reserveWorker" should "reserve an available worker" in runTest { fixture =>
    val worker = Worker("worker-01", WorkerStatus.Available, None, None, None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker))

      maybeReservedWorker <- fixture.transaction(
        fixture.workerDao.reserveWorker("worker-01", "owner-1", fixture.timestamp)
      )
      _ <- IO.delay {
        maybeReservedWorker mustBe defined
        maybeReservedWorker.value.status mustBe WorkerStatus.Reserved
        maybeReservedWorker.value.owner mustBe Some("owner-1")
        maybeReservedWorker.value.heartBeatAt mustBe Some(fixture.timestamp)
        maybeReservedWorker.value.taskAssignedAt mustBe None
      }
    } yield ()
  }

  it should "return None when trying to reserve non-available worker" in runTest { fixture =>
    val worker = Worker("worker-01", WorkerStatus.Paused, None, None, None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker))

      maybeReservedWorker <- fixture.transaction(
        fixture.workerDao.reserveWorker("worker-01", "owner-1", fixture.timestamp)
      )
      _ <- IO.delay { maybeReservedWorker mustBe None }
    } yield ()
  }

  "assignTask" should "assign a task to a reserved worker" in runTest { fixture =>
    val worker = Worker("worker-01", WorkerStatus.Available, None, None, None, None)

    for {
      _ <- fixture.transaction(insertScheduledVideo("video-1", fixture.timestamp, SchedulingStatus.Acquired))
      _ <- fixture.transaction(fixture.workerDao.insert(worker))
      _ <- fixture.transaction(fixture.workerDao.reserveWorker("worker-01", "owner-1", fixture.timestamp))

      maybeAssignedWorker <- fixture.transaction(
        fixture.workerDao.assignTask("worker-01", "video-1", "owner-1", fixture.timestamp.plusMillis(1000))
      )
      _ <- IO.delay {
        maybeAssignedWorker mustBe defined
        maybeAssignedWorker.value.status mustBe WorkerStatus.Active
        maybeAssignedWorker.value.scheduledVideoDownload mustBe defined
        maybeAssignedWorker.value.scheduledVideoDownload.value.videoMetadata.id mustBe "video-1"
        maybeAssignedWorker.value.taskAssignedAt mustBe Some(fixture.timestamp.plusMillis(1000))
      }
    } yield ()
  }

  "releaseWorker" should "release an active worker" in runTest { fixture =>
    val worker =
      Worker("worker-01", WorkerStatus.Active, Some(fixture.timestamp), Some(fixture.timestamp), None, Some("owner-1"))

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker))

      maybeReleasedWorker <- fixture.transaction(fixture.workerDao.releaseWorker("worker-01", "owner-1"))
      _ <- IO.delay {
        maybeReleasedWorker mustBe defined
        maybeReleasedWorker.value.status mustBe WorkerStatus.Available
        maybeReleasedWorker.value.scheduledVideoDownload mustBe None
        maybeReleasedWorker.value.taskAssignedAt mustBe None
        maybeReleasedWorker.value.heartBeatAt mustBe None
        maybeReleasedWorker.value.owner mustBe None
      }
    } yield ()
  }

  it should "not release a worker that has been claimed by another owner" in runTest { fixture =>
    for {
      _ <- fixture.transaction(insertScheduledVideo("video-1", fixture.timestamp, SchedulingStatus.Acquired))
      _ <- fixture.transaction(
        fixture.workerDao.insert(Worker("worker-01", WorkerStatus.Available, None, None, None, None))
      )

      // The worker was freed as stale while owner-1 was still using it, and owner-2 claimed it
      _ <- fixture.transaction(fixture.workerDao.reserveWorker("worker-01", "owner-2", fixture.timestamp))
      _ <- fixture.transaction(fixture.workerDao.assignTask("worker-01", "video-1", "owner-2", fixture.timestamp))

      maybeReleasedWorker <- fixture.transaction(fixture.workerDao.releaseWorker("worker-01", "owner-1"))
      maybeWorker <- fixture.transaction(fixture.workerDao.getById("worker-01"))

      _ <- IO.delay {
        maybeReleasedWorker mustBe None

        maybeWorker.value.status mustBe WorkerStatus.Active
        maybeWorker.value.owner mustBe Some("owner-2")
        maybeWorker.value.scheduledVideoDownload.map(_.videoMetadata.id) mustBe Some("video-1")
      }
    } yield ()
  }

  "updateHeartBeat" should "update worker heartbeat timestamp" in runTest { fixture =>
    val worker =
      Worker("worker-01", WorkerStatus.Active, Some(fixture.timestamp), Some(fixture.timestamp), None, Some("owner-1"))

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker))

      newTimestamp = fixture.timestamp.plusMillis(java.time.Duration.ofMinutes(1).toMillis)
      maybeUpdatedWorker <- fixture.transaction(fixture.workerDao.updateHeartBeat("worker-01", "owner-1", newTimestamp))
      _ <- IO.delay {
        maybeUpdatedWorker mustBe defined
        maybeUpdatedWorker.value.heartBeatAt mustBe Some(newTimestamp)
        maybeUpdatedWorker.value.taskAssignedAt mustBe Some(fixture.timestamp)
      }
    } yield ()
  }

  it should "return None for non-existent worker" in runTest { fixture =>
    for {
      maybeUpdatedWorker <-
        fixture.transaction(fixture.workerDao.updateHeartBeat("non-existent", "owner-1", fixture.timestamp))
      _ <- IO.delay { maybeUpdatedWorker mustBe None }
    } yield ()
  }

  it should "not update the heartbeat of a worker that is not owned by the owner" in runTest { fixture =>
    // The workers were paused by an admin, which removes the owner while the download is still winding down
    val pausedWorker = Worker("worker-01", WorkerStatus.Paused, None, None, None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(pausedWorker))

      maybeUpdatedWorker <- fixture.transaction(
        fixture.workerDao.updateHeartBeat("worker-01", "owner-1", fixture.timestamp)
      )
      heartBeatAt <- fixture.transaction(
        sql"SELECT heart_beat_at FROM worker WHERE id = 'worker-01'".query[Option[Instant]].unique
      )

      _ <- IO.delay {
        maybeUpdatedWorker mustBe None

        // A heartbeat on a paused worker would let the stale worker clean up turn it back into an available worker
        heartBeatAt mustBe None
      }
    } yield ()
  }

  "cleanUpStaleWorkers" should "clean up workers with old heartbeats" in runTest { fixture =>
    val staleWorker = Worker(
      "worker-01",
      WorkerStatus.Active,
      Some(fixture.timestamp.minus(java.time.Duration.ofHours(1))),
      Some(fixture.timestamp.minus(java.time.Duration.ofHours(1))),
      None,
      None
    )
    val activeWorker =
      Worker("worker-02", WorkerStatus.Active, Some(fixture.timestamp), Some(fixture.timestamp), None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(staleWorker))
      _ <- fixture.transaction(fixture.workerDao.insert(activeWorker))

      staleWorkers <- fixture.transaction(
        fixture.workerDao.cleanUpStaleWorkers(fixture.timestamp.minus(java.time.Duration.ofMinutes(30)))
      )
      _ <- IO.delay {
        staleWorkers.size mustBe 1
        staleWorkers.head.id mustBe "worker-01"
      }

      maybeCleanedWorker <- fixture.transaction(fixture.workerDao.getById("worker-01"))
      _ <- IO.delay {
        maybeCleanedWorker.value.status mustBe WorkerStatus.Available
        maybeCleanedWorker.value.scheduledVideoDownload mustBe None
      }
    } yield ()
  }

  it should "clean up active workers without task assignment" in runTest { fixture =>
    val invalidWorker = Worker("worker-01", WorkerStatus.Active, None, None, None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(invalidWorker))

      staleWorkers <- fixture.transaction(fixture.workerDao.cleanUpStaleWorkers(fixture.timestamp))
      _ <- IO.delay {
        staleWorkers.size mustBe 1
        staleWorkers.head.id mustBe "worker-01"
      }
    } yield ()
  }

  it should "not bring a deleted worker back" in runTest { fixture =>
    val staleTimestamp = fixture.timestamp.minus(java.time.Duration.ofHours(1))
    val deletedWorker =
      Worker("worker-01", WorkerStatus.Deleted, Some(staleTimestamp), Some(staleTimestamp), None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(deletedWorker))

      staleWorkers <-
        fixture.transaction(
          fixture.workerDao.cleanUpStaleWorkers(fixture.timestamp.minus(java.time.Duration.ofMinutes(5)))
        )
      maybeWorker <- fixture.transaction(fixture.workerDao.getById("worker-01"))

      _ <- IO.delay {
        staleWorkers mustBe empty
        maybeWorker.value.status mustBe WorkerStatus.Deleted
      }
    } yield ()
  }

  it should "return empty sequence when no stale workers" in runTest { fixture =>
    val activeWorker =
      Worker("worker-01", WorkerStatus.Active, Some(fixture.timestamp), Some(fixture.timestamp), None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(activeWorker))

      staleWorkers <- fixture.transaction(
        fixture.workerDao.cleanUpStaleWorkers(fixture.timestamp.minus(java.time.Duration.ofHours(1)))
      )
      _ <- IO.delay { staleWorkers mustBe empty }
    } yield ()
  }

  "updateWorkerStatuses" should "update all worker statuses" in runTest { fixture =>
    val worker1 =
      Worker("worker-01", WorkerStatus.Active, Some(fixture.timestamp), Some(fixture.timestamp), None, Some("owner-1"))
    val worker2 = Worker("worker-02", WorkerStatus.Reserved, Some(fixture.timestamp), None, None, Some("owner-2"))

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker1))
      _ <- fixture.transaction(fixture.workerDao.insert(worker2))

      updatedWorkers <- fixture.transaction(fixture.workerDao.updateWorkerStatuses(WorkerStatus.Paused))
      _ <- IO.delay {
        updatedWorkers.size mustBe 2
        updatedWorkers.forall(_.status == WorkerStatus.Paused) mustBe true
        updatedWorkers.forall(_.owner.isEmpty) mustBe true
        updatedWorkers.forall(_.taskAssignedAt.isEmpty) mustBe true
      }
    } yield ()
  }

  it should "not bring a deleted worker back when pausing and resuming the workers" in runTest { fixture =>
    for {
      _ <- fixture.transaction(
        fixture.workerDao.insert(Worker("worker-01", WorkerStatus.Available, None, None, None, None))
      )
      _ <- fixture.transaction(
        fixture.workerDao.insert(Worker("worker-02", WorkerStatus.Deleted, None, None, None, None))
      )

      pausedWorkers <- fixture.transaction(fixture.workerDao.updateWorkerStatuses(WorkerStatus.Paused))
      _ <- IO.delay {
        pausedWorkers.map(worker => worker.id -> worker.status).toMap mustBe
          Map("worker-01" -> WorkerStatus.Paused, "worker-02" -> WorkerStatus.Deleted)
      }

      resumedWorkers <- fixture.transaction(fixture.workerDao.updateWorkerStatuses(WorkerStatus.Available))
      _ <- IO.delay {
        resumedWorkers.map(worker => worker.id -> worker.status).toMap mustBe
          Map("worker-01" -> WorkerStatus.Available, "worker-02" -> WorkerStatus.Deleted)
      }
    } yield ()
  }

  it should "only resume paused workers, leaving the workers claimed since then alone" in runTest { fixture =>
    for {
      _ <- fixture.transaction(insertScheduledVideo("video-1", fixture.timestamp, SchedulingStatus.Acquired))
      _ <- fixture.transaction(
        fixture.workerDao.insert(Worker("worker-01", WorkerStatus.Available, None, None, None, None))
      )
      _ <- fixture.transaction(
        fixture.workerDao.insert(Worker("worker-02", WorkerStatus.Available, None, None, None, None))
      )

      // Each instance applies the resume message, so a late instance applies it after another one claimed a worker
      _ <- fixture.transaction(fixture.workerDao.updateWorkerStatuses(WorkerStatus.Paused))
      _ <- fixture.transaction(fixture.workerDao.updateWorkerStatuses(WorkerStatus.Available))
      _ <- fixture.transaction(fixture.workerDao.reserveWorker("worker-01", "owner-1", fixture.timestamp))
      _ <- fixture.transaction(fixture.workerDao.assignTask("worker-01", "video-1", "owner-1", fixture.timestamp))

      resumedWorkers <- fixture.transaction(fixture.workerDao.updateWorkerStatuses(WorkerStatus.Available))
      workersById = resumedWorkers.map(worker => worker.id -> worker).toMap

      _ <- IO.delay {
        workersById("worker-01").status mustBe WorkerStatus.Active
        workersById("worker-01").owner mustBe Some("owner-1")
        workersById("worker-01").scheduledVideoDownload.map(_.videoMetadata.id) mustBe Some("video-1")

        workersById("worker-02").status mustBe WorkerStatus.Available
      }
    } yield ()
  }

  "clearScheduledVideoDownload" should "clear scheduled video from worker" in runTest { fixture =>
    for {
      _ <- fixture.transaction(insertScheduledVideo("video-1", fixture.timestamp, SchedulingStatus.Acquired))

      worker = Worker("worker-01", WorkerStatus.Available, None, None, None, None)
      _ <- fixture.transaction(fixture.workerDao.insert(worker))
      _ <- fixture.transaction(fixture.workerDao.reserveWorker("worker-01", "owner-1", fixture.timestamp))
      _ <- fixture.transaction(fixture.workerDao.assignTask("worker-01", "video-1", "owner-1", fixture.timestamp))

      clearResult <- fixture.transaction(fixture.workerDao.clearScheduledVideoDownload("video-1"))
      _ <- IO.delay { clearResult mustBe 1 }

      maybeWorker <- fixture.transaction(fixture.workerDao.getById("worker-01"))
      _ <- IO.delay {
        maybeWorker.value.scheduledVideoDownload mustBe None
      }
    } yield ()
  }

  it should "return 0 when no worker has the scheduled video" in runTest { fixture =>
    val worker = Worker("worker-01", WorkerStatus.Available, None, None, None, None)

    for {
      _ <- fixture.transaction(fixture.workerDao.insert(worker))

      clearResult <- fixture.transaction(fixture.workerDao.clearScheduledVideoDownload("non-existent"))
      _ <- IO.delay { clearResult mustBe 0 }
    } yield ()
  }

  "getById with scheduled video" should "retrieve worker with scheduled video download" in runTest { fixture =>
    for {
      _ <- fixture.transaction(insertScheduledVideo("video-1", fixture.timestamp, SchedulingStatus.Acquired))

      worker = Worker("worker-01", WorkerStatus.Available, None, None, None, None)
      _ <- fixture.transaction(fixture.workerDao.insert(worker))
      _ <- fixture.transaction(fixture.workerDao.reserveWorker("worker-01", "owner-1", fixture.timestamp))
      _ <- fixture.transaction(fixture.workerDao.assignTask("worker-01", "video-1", "owner-1", fixture.timestamp))

      maybeWorker <- fixture.transaction(fixture.workerDao.getById("worker-01"))
      _ <- IO.delay {
        maybeWorker mustBe defined
        maybeWorker.value.scheduledVideoDownload mustBe defined
        maybeWorker.value.scheduledVideoDownload.value.videoMetadata.id mustBe "video-1"
        maybeWorker.value.scheduledVideoDownload.value.videoMetadata.title mustBe "Test Video video-1"
      }
    } yield ()
  }

  "Assignment" should "respect a pause after acquisition" in runTest { f =>
    val t = f.timestamp
    val w = Worker("worker-01", WorkerStatus.Available, None, None, None, None)
    for {
      _ <- f.transaction(f.workerDao.insert(w))
      _ <- f.transaction(f.workerDao.reserveWorker(w.id, "owner", t))
      _ <- f.transaction(insertScheduledVideo("v", t))
      _ <- f.transaction(f.schedulingDao.acquireTask(t.plusSeconds(1)))
      paused <- f.transaction(
        f.schedulingDao.transitionSchedulingStatusById(
          "v",
          cats.data.NonEmptyList.one(SchedulingStatus.Acquired),
          SchedulingStatus.Paused,
          t.plusSeconds(2),
          None
        )
      )
      _ <- IO { paused.value.status mustBe SchedulingStatus.Paused }
      assignment <- f.transaction(f.workerDao.assignTask(w.id, "v", "owner", t.plusSeconds(3))).attempt
      _ <- IO { assignment.isLeft mustBe true }
      result <- f.transaction(f.schedulingDao.getById("v", None))
      _ <- IO { result.value.status mustBe SchedulingStatus.Paused }
    } yield ()
  }

  "Recovery" should "pick up a download abandoned before video insertion" in runTest { f =>
    for {
      _ <- f.transaction(insertScheduledVideo("v", f.timestamp, SchedulingStatus.Downloaded))
      _ <- f.transaction(f.schedulingDao.updateTimedOutTasks(2.minutes, f.timestamp.plusSeconds(3600)))
      result <- f.transaction(f.schedulingDao.getById("v", None))
      _ <- IO { result.value.status mustBe SchedulingStatus.Stale }
    } yield ()
  }

  it should "leave a downloaded task alone while its worker is still processing it" in runTest { f =>
    val now = f.timestamp
    val worker = Worker("worker-01", WorkerStatus.Available, None, None, None, None)
    for {
      _ <- f.transaction(insertScheduledVideo("v", now, SchedulingStatus.Acquired))
      _ <- f.transaction(f.workerDao.insert(worker))
      _ <- f.transaction(f.workerDao.reserveWorker(worker.id, "owner", now))
      _ <- f.transaction(f.workerDao.assignTask(worker.id, "v", "owner", now))
      _ <- f.transaction(f.schedulingDao.updateSchedulingStatusById("v", SchedulingStatus.Downloaded, now))
      _ <- f.transaction(f.workerDao.updateHeartBeat(worker.id, "owner", now.plusSeconds(170)))
      stale <- f.transaction(f.schedulingDao.updateTimedOutTasks(2.minutes, now.plusSeconds(180)))
      _ <- IO { stale mustBe empty }
    } yield ()
  }

  it should "only time out an active task once its worker stops sending heartbeats" in runTest { f =>
    val now = f.timestamp
    val worker = Worker("worker-01", WorkerStatus.Available, None, None, None, None)
    for {
      _ <- f.transaction(insertScheduledVideo("v", now, SchedulingStatus.Acquired))
      _ <- f.transaction(f.workerDao.insert(worker))
      _ <- f.transaction(f.workerDao.reserveWorker(worker.id, "owner", now))
      _ <- f.transaction(f.workerDao.assignTask(worker.id, "v", "owner", now))
      _ <- f.transaction(f.workerDao.updateHeartBeat(worker.id, "owner", now.plusSeconds(170)))

      // The progress is saved by the API, so it stops being updated while the API or the message broker is down
      healthy <- f.transaction(f.schedulingDao.updateTimedOutTasks(2.minutes, now.plusSeconds(180)))
      _ <- IO { healthy mustBe empty }

      abandoned <- f.transaction(f.schedulingDao.updateTimedOutTasks(2.minutes, now.plusSeconds(300)))
      _ <- IO { abandoned.map(_.status) mustBe Seq(SchedulingStatus.Stale) }
    } yield ()
  }

}
