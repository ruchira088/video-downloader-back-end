package com.ruchij.api.daos.resettoken

import com.ruchij.core.daos.resettoken.DoobieCredentialsResetTokenDao

import cats.effect.IO
import cats.implicits.*
import com.ruchij.core.messaging.models.PasswordResetRequested
import com.ruchij.core.daos.doobie.DoobieCustomMappings.instantPut
import com.ruchij.core.daos.resettoken.models.CredentialsResetToken
import com.ruchij.api.daos.user.DoobieUserDao
import com.ruchij.api.daos.user.models.{Email, Role, User}
import com.ruchij.core.test.{PostgresTestDatabase, TestDatabase}
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.types.TimeUtils
import doobie.implicits.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

class PostgresDoobieCredentialsResetTokenDaoSpec extends DoobieCredentialsResetTokenDaoSpec with PostgresTestDatabase

abstract class DoobieCredentialsResetTokenDaoSpec extends AnyFlatSpec with Matchers with TestDatabase {

  private def insertUser(user: User) =
    DoobieUserDao.insert(user) *> sql"""INSERT INTO credentials (user_id, last_updated_at, hashed_password)
    VALUES (${user.id}, ${user.createdAt.minusSeconds(1)}, 'hash')""".update.run

  "DoobieCredentialsResetTokenDao" should "perform CRUD operations" in runIO {
    transactor.use { transactor =>
      val timestamp = TimeUtils.instantOf(2021, 10, 18, 18, 5, 44, 100)
      val user = User("my-user-id", timestamp, "John", "Doe", Email("john@ruchij.com"), Role.User)
      val credentialsResetToken = CredentialsResetToken("my-user-id", timestamp, "my-token")

      for {
        _ <- transactor(insertUser(user))
        request = PasswordResetRequested(user.email.value, "test", timestamp)
        issued <- transactor(DoobieCredentialsResetTokenDao.issue(request, credentialsResetToken.token, timestamp))
        _ <- IO.delay(issued mustBe Some(credentialsResetToken))
        findResult <- transactor(DoobieCredentialsResetTokenDao.find("my-user-id", "my-token"))
        _ <- IO.delay(findResult mustBe Some(credentialsResetToken))

        noResult <- transactor(DoobieCredentialsResetTokenDao.find("another-user-id", "my-token"))
        _ <- IO.delay(noResult mustBe None)

        deletionResult <- transactor(DoobieCredentialsResetTokenDao.delete("my-user-id", "my-token"))
        _ <- IO.delay(deletionResult mustBe 1)

        anotherFindResult <- transactor(DoobieCredentialsResetTokenDao.find("my-user-id", "my-token"))
        _ <- IO.delay(anotherFindResult mustBe None)
      } yield (): Unit
    }
  }

  it should "store only a digest, throttle concurrent requests and replace the previous link after one minute" in runIO {
    transactor.use { tx =>
      val timestamp = TimeUtils.instantOf(2021, 10, 18, 18, 5, 44, 100)
      val user = User("user", timestamp, "John", "Doe", Email("john@ruchij.com"), Role.User)
      val first = CredentialsResetToken(user.id, timestamp, "first")
      val next = first.copy(createdAt = timestamp.plusSeconds(60), token = "next")
      val dao = DoobieCredentialsResetTokenDao
      for {
        _ <- tx(insertUser(user))
        request = PasswordResetRequested(user.email.value, "first", timestamp)
        results <- List("first", "second").parTraverse(id =>
          tx(dao.issue(request.copy(requestId = id), first.token, timestamp))
        )
        stored <- tx(sql"SELECT token FROM credentials_reset_token WHERE user_id = ${user.id}".query[String].unique)
        winner <- tx(
          sql"SELECT request_id FROM credentials_reset_token WHERE user_id = ${user.id}".query[String].unique
        )
        _ <- tx(dao.markDelivered(first))
        replay <- tx(dao.issue(request.copy(requestId = winner), "other", timestamp.plusSeconds(90)))
        early <- tx(
          dao.issue(
            request.copy(requestId = "early", requestedAt = timestamp.plusSeconds(59)),
            "early",
            timestamp.plusSeconds(59)
          )
        )
        original <- tx(dao.find(user.id, first.token))
        replaced <- tx(
          dao.issue(request.copy(requestId = "next", requestedAt = next.createdAt), next.token, next.createdAt)
        )
        expired <- tx(dao.find(user.id, first.token))
        current <- tx(dao.find(user.id, next.token))
      } yield {
        results.flatten mustBe List(first)
        replay mustBe None
        stored must fullyMatch regex "[0-9a-f]{64}"
        early mustBe None
        original mustBe Some(first)
        replaced mustBe Some(next)
        expired mustBe None
        current mustBe Some(next)
      }
    }
  }

  it should "recover abandoned delivery without racing a live worker or replacing a sent link" in runIO {
    transactor.use { tx =>
      val now = TimeUtils.instantOf(2026, 1, 2, 12, 0)
      val user = User("user", now, "Jane", "Doe", Email("test@example.com"), Role.User)
      val request = PasswordResetRequested(user.email.value, "request", now)
      val dao = DoobieCredentialsResetTokenDao
      for {
        _ <- tx(insertUser(user))
        _ <- tx(dao.issue(request, "lost", now))
        busy <- tx(dao.issue(request, "duplicate", now.plusSeconds(30))).attempt
        resumed <- tx(dao.issue(request, "new", now.plusSeconds(120)))
        _ <- tx(dao.markDelivered(resumed.get))
        replay <- tx(dao.issue(request, "duplicate", now.plusSeconds(300)))
        _ <- tx(dao.delete(user.id, "new"))
        _ <- tx(
          sql"UPDATE credentials SET last_updated_at = ${now.plusSeconds(301)} WHERE user_id = ${user.id}".update.run
        )
        consumed <- tx(dao.issue(request, "duplicate", now.plusSeconds(302)))
      } yield {
        busy.isLeft mustBe true
        resumed.map(_.token) mustBe Some("new")
        replay mustBe None
        consumed mustBe None
      }
    }
  }
}
