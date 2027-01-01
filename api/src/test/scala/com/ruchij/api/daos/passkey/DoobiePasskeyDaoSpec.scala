package com.ruchij.api.daos.passkey

import cats.effect.IO
import cats.implicits.*
import cats.~>
import com.ruchij.api.daos.passkey.models.Passkey
import com.ruchij.api.daos.user.DoobieUserDao
import com.ruchij.api.daos.user.models.{Email, Role, User}
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.test.{PostgresTestDatabase, TestDatabase}
import com.ruchij.core.types.TimeUtils
import doobie.ConnectionIO
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.time.Duration

class PostgresDoobiePasskeyDaoSpec extends DoobiePasskeyDaoSpec with PostgresTestDatabase

abstract class DoobiePasskeyDaoSpec extends AnyFlatSpec with Matchers with TestDatabase {
  private val timestamp = TimeUtils.instantOf(2027, 1, 1, 10, 30, 0, 123)

  private def user(id: String): User =
    User(id, timestamp, "John", "Doe", Email(s"$id@ruchij.com"), Role.User)

  private val passkey =
    Passkey(
      "credential-1",
      "user-1",
      "public-key",
      5,
      backupEligible = true,
      backedUp = false,
      List("internal", "hybrid"),
      "Chrome on macOS",
      timestamp,
      None
    )

  private val newerPasskey =
    passkey.copy(credentialId = "credential-2", transports = Nil, createdAt = timestamp.plus(Duration.ofHours(1)))

  private val otherUsersPasskey = passkey.copy(credentialId = "credential-3", userId = "user-2")

  private def runTest(test: (ConnectionIO ~> IO) => IO[Any]): Unit =
    runIO {
      transactor.use { transaction =>
        transaction {
          List(user("user-1"), user("user-2")).traverse_(DoobieUserDao.insert(_).void) *>
            List(newerPasskey, passkey, otherUsersPasskey).traverse_(DoobiePasskeyDao.insert(_).void)
        }.productR(test(transaction)).void
      }
    }

  "DoobiePasskeyDao" should "find passkeys by credential ID, with and without transports" in runTest { transaction =>
    for {
      found <- transaction(DoobiePasskeyDao.findByCredentialId("credential-1"))
      withoutTransports <- transaction(DoobiePasskeyDao.findByCredentialId("credential-2"))
      missing <- transaction(DoobiePasskeyDao.findByCredentialId("missing"))
    } yield {
      found mustBe Some(passkey)
      withoutTransports mustBe Some(newerPasskey)
      missing mustBe None
    }
  }

  it should "find only the user's own passkeys, oldest first" in runTest { transaction =>
    transaction(DoobiePasskeyDao.findByUserId("user-1")).map(_ mustBe List(passkey, newerPasskey))
  }

  it should "record a use without changing anything else" in runTest { transaction =>
    val usedAt = timestamp.plus(Duration.ofDays(1))

    for {
      updated <- transaction(DoobiePasskeyDao.recordUse("credential-1", 6, backedUp = true, usedAt))
      found <- transaction(DoobiePasskeyDao.findByCredentialId("credential-1"))
      other <- transaction(DoobiePasskeyDao.findByCredentialId("credential-2"))
    } yield {
      updated mustBe 1
      found mustBe Some(passkey.copy(signatureCount = 6, backedUp = true, lastUsedAt = Some(usedAt)))
      other mustBe Some(newerPasskey)
    }
  }

  it should "rename and delete the user's own passkey" in runTest { transaction =>
    for {
      renamed <- transaction(DoobiePasskeyDao.rename("user-1", "credential-1", "Laptop"))
      found <- transaction(DoobiePasskeyDao.findByCredentialId("credential-1"))
      deleted <- transaction(DoobiePasskeyDao.delete("user-1", "credential-1"))
      remaining <- transaction(DoobiePasskeyDao.findByUserId("user-1"))
    } yield {
      renamed mustBe 1
      found mustBe Some(passkey.copy(name = "Laptop"))
      deleted mustBe 1
      remaining mustBe List(newerPasskey)
    }
  }

  it should "not rename or delete another user's passkey" in runTest { transaction =>
    for {
      renamed <- transaction(DoobiePasskeyDao.rename("user-1", "credential-3", "Mine now"))
      deleted <- transaction(DoobiePasskeyDao.delete("user-1", "credential-3"))
      found <- transaction(DoobiePasskeyDao.findByCredentialId("credential-3"))
    } yield {
      renamed mustBe 0
      deleted mustBe 0
      found mustBe Some(otherUsersPasskey)
    }
  }

  it should "delete all of a user's passkeys" in runTest { transaction =>
    for {
      deleted <- transaction(DoobiePasskeyDao.deleteByUserId("user-1"))
      remaining <- transaction(DoobiePasskeyDao.findByUserId("user-1"))
      others <- transaction(DoobiePasskeyDao.findByUserId("user-2"))
    } yield {
      deleted mustBe 2
      remaining mustBe Nil
      others mustBe List(otherUsersPasskey)
    }
  }
}
