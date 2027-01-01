package com.ruchij.api.services.passkey

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cats.effect.{IO, Ref}
import cats.implicits.*
import cats.~>
import com.ruchij.api.daos.credentials.DoobieCredentialsDao
import com.ruchij.api.daos.credentials.models.Credentials
import com.ruchij.api.daos.passkey.models.Passkey
import com.ruchij.api.daos.passkey.{DoobiePasskeyDao, PasskeyDao}
import com.ruchij.api.daos.user.DoobieUserDao
import com.ruchij.api.daos.user.models.{Email, Role, User}
import com.ruchij.api.exceptions.{AuthenticationException, AuthorizationException, ResourceConflictException}
import com.ruchij.api.services.authentication.AuthenticationService.{Password, Secret}
import com.ruchij.api.services.authentication.models.AuthenticationToken
import com.ruchij.api.services.authentication.models.AuthenticationToken.{
  AuthenticationKeySpace,
  AuthenticationTokenKey
}
import com.ruchij.api.services.authentication.{AuthenticationServiceImpl, SessionIssuer}
import com.ruchij.api.services.hashing.BCryptPasswordHashingService
import com.ruchij.api.services.passkey.models.PasskeyCeremony.given
import com.ruchij.api.test.utils.SoftwareAuthenticator
import com.ruchij.core.exceptions.{ResourceNotFoundException, ValidationException}
import com.ruchij.core.kv.{InMemoryKeyValueStore, KeySpacedKeyValueStore}
import com.ruchij.core.test.IOSupport.{error, runIO}
import com.ruchij.core.test.PostgresTestDatabase
import com.ruchij.core.types.{Clock, TimeUtils}
import doobie.ConnectionIO
import io.circe.Json
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers
import org.scalatest.{Assertion, OptionValues}
import org.slf4j.LoggerFactory

import java.nio.charset.StandardCharsets
import java.sql.SQLException
import java.time.{Duration, Instant}
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

class PasskeyServiceImplSpec extends AnyFlatSpec with Matchers with OptionValues with PostgresTestDatabase {
  private val RpId = "videos.ruchij.com"
  private val Origin = "https://videos.ruchij.com"
  private val CorrectPassword = Password("correct-password")
  private val Start: Instant = TimeUtils.instantOf(2027, 1, 1, 10, 0)

  private val RejectedLogin = AuthenticationException("Unable to sign in with this passkey")
  private val ExpiredRegistration = ValidationException("This request has expired. Try again.")
  private val RejectedRegistration = ValidationException("Unable to add this passkey")
  private val InvalidName = ValidationException("The name must have 1 to 100 characters")

  private val ann = User("ann-id", Start, "Ann::Lee", "O'Neil", Email("ann@ruchij.com"), Role.User)
  private val bob = User("bob-id", Start, "Bob", "Smith", Email("bob@ruchij.com"), Role.User)

  private final class Fixture(val now: Ref[IO, Instant], val passkeyDao: PasskeyDao[ConnectionIO])(using
    val transaction: ConnectionIO ~> IO
  ) {
    private val keyValueStore = new InMemoryKeyValueStore[IO]
    private val passwordHashingService = new BCryptPasswordHashingService[IO]

    given clock: Clock[IO] = new Clock[IO] {
      override def timestamp: IO[Instant] = now.get
    }

    private val authenticationKeyStore =
      new KeySpacedKeyValueStore[IO, AuthenticationTokenKey, AuthenticationToken](AuthenticationKeySpace, keyValueStore)

    val sessionIssuer = new SessionIssuer[IO](authenticationKeyStore, 30.days)

    val authenticationService =
      new AuthenticationServiceImpl[IO, ConnectionIO](
        authenticationKeyStore,
        passwordHashingService,
        DoobieUserDao,
        DoobieCredentialsDao,
        30.days
      )

    val passkeyService: PasskeyService[IO] =
      new PasskeyServiceImpl[IO, ConnectionIO](
        authenticationKeyStore,
        new KeySpacedKeyValueStore(LoginCeremonyKeySpace, keyValueStore),
        new KeySpacedKeyValueStore(RegistrationCeremonyKeySpace, keyValueStore),
        passwordHashingService,
        DoobieUserDao,
        DoobieCredentialsDao,
        passkeyDao,
        sessionIssuer,
        RpId,
        Set(Origin)
      )

    def advance(duration: Duration): IO[Unit] = now.update(_.plus(duration))

    def setPassword(user: User, password: Password): IO[Unit] =
      for {
        timestamp <- now.get
        hashedPassword <- passwordHashingService.hashPassword(password)
        credentials = Credentials(user.id, timestamp, hashedPassword)
        updated <- transaction(DoobieCredentialsDao.update(credentials))
        _ <- if (updated == 0) transaction(DoobieCredentialsDao.insert(credentials)) else IO.unit
      } yield ()

    def createUser(user: User): IO[Unit] =
      transaction(DoobieUserDao.insert(user)) *> setPassword(user, CorrectPassword)

    def session(user: User): IO[Secret] =
      authenticationService.login(user.email, CorrectPassword).map(_.secret)

    def register(user: User, authenticator: SoftwareAuthenticator, name: String = "Laptop"): IO[Passkey] =
      for {
        secret <- session(user)
        ceremony <- passkeyService.startRegistration(user, secret, None)
        response <- IO.delay(authenticator.register(ceremony.options))
        passkey <- passkeyService.finishRegistration(user, ceremony.ceremonyId, name, response)
      } yield passkey

    def signIn(authenticator: SoftwareAuthenticator): IO[AuthenticationToken] =
      rejectableSignIn(options => authenticator.signIn(options))

    def rejectableSignIn(respond: Json => Json): IO[AuthenticationToken] =
      for {
        ceremony <- passkeyService.startLogin
        response <- IO.delay(respond(ceremony.options))
        token <- passkeyService.finishLogin(ceremony.ceremonyId, response)
      } yield token
  }

  private def authenticator(synced: Boolean = true): SoftwareAuthenticator =
    new SoftwareAuthenticator(Origin, RpId, synced)

  private def runTest(test: Fixture => IO[Any]): Unit = runTestWith(DoobiePasskeyDao)(test)

  private def runTestWith(passkeyDao: PasskeyDao[ConnectionIO])(test: Fixture => IO[Any]): Unit =
    runIO {
      transactor.use { transaction =>
        given (ConnectionIO ~> IO) = transaction

        for {
          now <- Ref.of[IO, Instant](Start)
          fixture = new Fixture(now, passkeyDao)
          _ <- List(ann, bob).traverse_(fixture.createUser)
          _ <- test(fixture)
        } yield ()
      }
    }

  /** Registers a passkey for Ann, and expects signing in with the response to be rejected */
  private def rejectsSignIn(respond: (SoftwareAuthenticator, Json) => Json): Unit = runTest { fixture =>
    val device = authenticator()

    for {
      _ <- fixture.register(ann, device)
      error <- fixture.rejectableSignIn(options => respond(device, options)).error
    } yield error mustBe RejectedLogin
  }

  private def rejectsRegistration(respond: (SoftwareAuthenticator, Json) => Json): Unit = runTest { fixture =>
    import fixture.passkeyService

    for {
      secret <- fixture.session(ann)
      ceremony <- passkeyService.startRegistration(ann, secret, None)
      error <-
        passkeyService
          .finishRegistration(ann, ceremony.ceremonyId, "Laptop", respond(authenticator(), ceremony.options))
          .error
      passkeys <- passkeyService.findByUser(ann)
    } yield {
      error mustBe RejectedRegistration
      passkeys mustBe Nil
    }
  }

  "A passkey" should "sign in the user who registered it, with a session that authenticates them" in runTest {
    fixture =>
      val device = authenticator()

      for {
        registered <- fixture.register(ann, device, "  Laptop  ")
        _ <- fixture.register(bob, authenticator())
        _ <- fixture.advance(Duration.ofDays(1))
        token <- fixture.signIn(device)
        (_, user) <- fixture.authenticationService.authenticate(token.secret)
        passkeys <- fixture.passkeyService.findByUser(ann)
      } yield {
        registered.name mustBe "Laptop"
        registered.credentialId mustBe device.credentialId
        registered.transports.toSet mustBe Set("internal", "hybrid")
        registered.backupEligible mustBe true
        registered.lastUsedAt mustBe None
        token.userId mustBe ann.id
        token.credentialsLastUpdatedAt mustBe Start
        token.issuedAt mustBe Start.plus(Duration.ofDays(1))
        user mustBe ann
        passkeys mustBe List(registered.copy(lastUsedAt = Some(Start.plus(Duration.ofDays(1)))))
      }
  }

  it should "sign in again with a counting authenticator, whose count is stored" in runTest { fixture =>
    val device = authenticator(synced = false)

    for {
      _ <- fixture.register(ann, device)
      _ <- fixture.signIn(device)
      _ <- fixture.signIn(device)
      passkeys <- fixture.passkeyService.findByUser(ann)
    } yield passkeys.map(passkey => (passkey.signatureCount, passkey.backupEligible)) mustBe List((2, false))
  }

  it should "have its sessions revoked by a password reset, but still sign in afterwards" in runTest { fixture =>
    val device = authenticator()

    for {
      _ <- fixture.register(ann, device)
      before <- fixture.signIn(device)
      _ <- fixture.advance(Duration.ofMinutes(1))
      _ <- fixture.setPassword(ann, Password("new-password"))
      revoked <- fixture.authenticationService.authenticate(before.secret).error
      after <- fixture.signIn(device)
      (_, user) <- fixture.authenticationService.authenticate(after.secret)
    } yield {
      revoked mustBe AuthenticationException.RevokedAuthenticationToken
      user mustBe ann
    }
  }

  "startLogin" should "require user verification without naming any account" in runTest { fixture =>
    for {
      _ <- fixture.register(ann, authenticator())
      ceremony <- fixture.passkeyService.startLogin
    } yield {
      val options = ceremony.options.hcursor
      options.get[String]("rpId") mustBe Right(RpId)
      options.get[String]("userVerification") mustBe Right("required")
      options.get[Option[List[Json]]]("allowCredentials").map(_.toList.flatten) mustBe Right(Nil)
    }
  }

  "A ceremony" should "last 10 minutes" in {
    LoginCeremonyKeySpace.maybeTtl mustBe Some(10.minutes)
    RegistrationCeremonyKeySpace.maybeTtl mustBe Some(10.minutes)
  }

  "finishLogin" should "reject a ceremony that was already used" in runTest { fixture =>
    val device = authenticator()

    for {
      _ <- fixture.register(ann, device)
      ceremony <- fixture.passkeyService.startLogin
      response = device.signIn(ceremony.options)
      _ <- fixture.passkeyService.finishLogin(ceremony.ceremonyId, response)
      error <- fixture.passkeyService.finishLogin(ceremony.ceremonyId, response).error
    } yield error mustBe RejectedLogin
  }

  it should "issue one session when the same response is submitted twice at once" in runTest { fixture =>
    val device = authenticator()

    for {
      _ <- fixture.register(ann, device)
      ceremony <- fixture.passkeyService.startLogin
      response = device.signIn(ceremony.options)
      outcomes <-
        List.fill(2)(fixture.passkeyService.finishLogin(ceremony.ceremonyId, response).attempt).parSequence
    } yield outcomes.count(_.isRight) mustBe 1
  }

  it should "reject an unknown ceremony, and one that was started to add a passkey" in runTest { fixture =>
    val device = authenticator()

    for {
      _ <- fixture.register(ann, device)
      secret <- fixture.session(ann)
      registration <- fixture.passkeyService.startRegistration(ann, secret, None)
      response = device.signIn(registration.options)
      unknown <- fixture.passkeyService.finishLogin("unknown", response).error
      wrongKind <- fixture.passkeyService.finishLogin(registration.ceremonyId, response).error
    } yield {
      unknown mustBe RejectedLogin
      wrongKind mustBe RejectedLogin
    }
  }

  it should "reject another origin" in {
    rejectsSignIn((device, options) => device.signIn(options, origin = "https://staging.videos.ruchij.com"))
  }

  it should "reject another relying party" in {
    rejectsSignIn((device, options) => device.signIn(options, rpId = "example.com"))
  }

  it should "reject a user who was not verified" in {
    rejectsSignIn((device, options) => device.signIn(options, userVerified = false))
  }

  it should "reject a signature from another key" in {
    rejectsSignIn((device, options) => device.signIn(options, signingKey = SoftwareAuthenticator.newKeyPair()))
  }

  it should "reject another user's handle" in {
    rejectsSignIn { (device, options) =>
      val bobsHandle = SoftwareAuthenticator.encode(bob.id.getBytes(StandardCharsets.UTF_8))
      device.signIn(options, userHandle = Some(bobsHandle))
    }
  }

  it should "reject a malformed credential" in { rejectsSignIn((_, _) => Json.obj()) }

  it should "reject a null credential" in { rejectsSignIn((_, _) => Json.Null) }

  it should "reject a signature that is not one" in {
    rejectsSignIn { (device, options) =>
      device.signIn(options).deepMerge(Json.obj("response" -> Json.obj("signature" -> Json.fromString("AAAA"))))
    }
  }

  it should "not let a client write its own log lines" in runTest { fixture =>
    val logger = LoggerFactory.getLogger(classOf[PasskeyServiceImpl[IO, ConnectionIO]]).asInstanceOf[Logger]
    val logged = new ListAppender[ILoggingEvent]
    val credential =
      Json.obj("type" -> Json.fromString("x\r\n2027-01-01 FAKE\u2028LOG\u0085LINE" + "x".repeat(10000)))

    val attempts =
      for {
        secret <- fixture.session(ann)
        ceremony <- fixture.passkeyService.startRegistration(ann, secret, None)
        _ <- fixture.passkeyService.finishRegistration(ann, ceremony.ceremonyId, "Laptop", credential).error
        _ <- fixture.rejectableSignIn(_ => credential).error
      } yield ()

    IO.delay {
      logged.start()
      logger.addAppender(logged)
    } *> attempts.guarantee(IO.delay(logger.detachAppender(logged)).void).map { _ =>
      val messages = logged.list.asScala.map(_.getFormattedMessage).toList

      messages must have size 2
      messages.foreach { message =>
        message must include("FAKE")
        message.exists(character => character.isControl || character == '\u2028') mustBe false
        message.length must be < 1000
      }
      succeed
    }
  }

  it should "reject a passkey that was removed" in runTest { fixture =>
    val device = authenticator()

    for {
      _ <- fixture.register(ann, device)
      _ <- fixture.passkeyService.delete(ann, device.credentialId)
      error <- fixture.signIn(device).error
    } yield error mustBe RejectedLogin
  }

  it should "reject an authenticator whose signature count went down" in runTest { fixture =>
    val device = authenticator(synced = false)

    for {
      _ <- fixture.register(ann, device)
      _ <- fixture.signIn(device)
      _ <- fixture.signIn(device)
      _ <- IO.delay(device.resetSignatureCount())
      error <- fixture.signIn(device).error
    } yield error mustBe RejectedLogin
  }

  it should "not report a database failure as a rejected passkey" in {
    runTestWith(PasskeyServiceImplSpec.UnavailablePasskeyDao) { fixture =>
      for {
        ceremony <- fixture.passkeyService.startLogin
        device = authenticator()
        error <- fixture.passkeyService.finishLogin(ceremony.ceremonyId, device.signIn(ceremony.options)).error
      } yield error mustBe a[SQLException]
    }
  }

  "startRegistration" should "ask for a verified passkey that the user does not have yet" in runTest { fixture =>
    for {
      existing <- fixture.register(ann, authenticator())
      secret <- fixture.session(ann)
      ceremony <- fixture.passkeyService.startRegistration(ann, secret, None)
    } yield {
      val options = ceremony.options.hcursor
      val selection = options.downField("authenticatorSelection")

      options.downField("rp").get[String]("id") mustBe Right(RpId)
      options.downField("user").get[String]("name") mustBe Right("ann@ruchij.com")
      options.downField("user").get[String]("displayName") mustBe Right("Ann::Lee O'Neil")
      options.get[String]("attestation") mustBe Right("none")
      selection.get[String]("residentKey") mustBe Right("required")
      selection.get[String]("userVerification") mustBe Right("required")
      options.downField("excludeCredentials").downArray.get[String]("id") mustBe Right(existing.credentialId)
    }
  }

  it should "need the password once the session is over 10 minutes old" in runTest { fixture =>
    import fixture.passkeyService

    for {
      secret <- fixture.session(ann)
      _ <- fixture.advance(Duration.ofMinutes(9))
      recent <- passkeyService.startRegistration(ann, secret, None).attempt
      _ <- fixture.advance(Duration.ofMinutes(2))
      withoutPassword <- passkeyService.startRegistration(ann, secret, None).error
      wrongPassword <- passkeyService.startRegistration(ann, secret, Some(Password("wrong"))).error
      withPassword <- passkeyService.startRegistration(ann, secret, Some(CorrectPassword)).attempt
    } yield {
      recent.isRight mustBe true
      withoutPassword mustBe AuthorizationException("Enter your password to add a passkey")
      wrongPassword mustBe ValidationException("Incorrect password")
      withPassword.isRight mustBe true
    }
  }

  it should "still need the password when the old session was renewed" in runTest { fixture =>
    for {
      secret <- fixture.session(ann)
      _ <- fixture.advance(Duration.ofMinutes(11))
      _ <- fixture.authenticationService.authenticate(secret)
      error <- fixture.passkeyService.startRegistration(ann, secret, None).error
    } yield error mustBe an[AuthorizationException]
  }

  it should "reject a user whose ID does not fit in a user handle" in runTest { fixture =>
    val user = ann.copy(id = "a" * 65, email = Email("long@ruchij.com"))

    for {
      _ <- fixture.createUser(user)
      secret <- fixture.session(user)
      error <- fixture.passkeyService.startRegistration(user, secret, None).error
    } yield error mustBe ValidationException("Passkeys are not available for this account")
  }

  "finishRegistration" should "reject a ceremony that another user started, or that was already used" in runTest {
    fixture =>
      import fixture.passkeyService

      for {
        secret <- fixture.session(ann)
        ceremony <- passkeyService.startRegistration(ann, secret, None)
        response = authenticator().register(ceremony.options)
        otherUser <- passkeyService.finishRegistration(bob, ceremony.ceremonyId, "Laptop", response).error
        used <- passkeyService.finishRegistration(ann, ceremony.ceremonyId, "Laptop", response).error
        passkeys <- List(ann, bob).flatTraverse(passkeyService.findByUser)
      } yield {
        otherUser mustBe ExpiredRegistration
        used mustBe ExpiredRegistration
        passkeys mustBe Nil
      }
  }

  it should "reject another origin" in {
    rejectsRegistration((device, options) => device.register(options, origin = "https://example.com"))
  }

  it should "reject a user who was not verified" in {
    rejectsRegistration((device, options) => device.register(options, userVerified = false))
  }

  it should "reject a malformed credential" in { rejectsRegistration((_, _) => Json.obj()) }

  it should "reject a null credential" in { rejectsRegistration((_, _) => Json.Null) }

  it should "reject an invalid name without using up the ceremony" in runTest { fixture =>
    import fixture.passkeyService

    for {
      secret <- fixture.session(ann)
      ceremony <- passkeyService.startRegistration(ann, secret, None)
      response = authenticator().register(ceremony.options)
      blank <- passkeyService.finishRegistration(ann, ceremony.ceremonyId, "   ", response).error
      long <- passkeyService.finishRegistration(ann, ceremony.ceremonyId, "a" * 101, response).error
      passkey <- passkeyService.finishRegistration(ann, ceremony.ceremonyId, "a" * 100, response)
    } yield {
      blank mustBe InvalidName
      long mustBe InvalidName
      passkey.name mustBe "a" * 100
    }
  }

  it should "not add the same credential twice, even to another account" in runTest { fixture =>
    val device = authenticator()

    for {
      _ <- fixture.register(ann, device)
      error <- fixture.register(bob, device).error
      passkeys <- fixture.passkeyService.findByUser(bob)
    } yield {
      error mustBe ResourceConflictException("This passkey has already been added")
      passkeys mustBe Nil
    }
  }

  "rename and delete" should "change the user's own passkey" in runTest { fixture =>
    import fixture.passkeyService

    for {
      passkey <- fixture.register(ann, authenticator())
      renamed <- passkeyService.rename(ann, passkey.credentialId, " Phone ")
      invalidName <- passkeyService.rename(ann, passkey.credentialId, "").error
      deleted <- passkeyService.delete(ann, passkey.credentialId)
      remaining <- passkeyService.findByUser(ann)
    } yield {
      renamed mustBe passkey.copy(name = "Phone")
      invalidName mustBe InvalidName
      deleted mustBe renamed
      remaining mustBe Nil
    }
  }

  it should "not find another user's passkey" in runTest { fixture =>
    import fixture.passkeyService

    def isNotFound(throwable: Throwable): Assertion =
      throwable mustBe ResourceNotFoundException("Passkey not found")

    for {
      passkey <- fixture.register(ann, authenticator())
      renameError <- passkeyService.rename(bob, passkey.credentialId, "Mine").error
      deleteError <- passkeyService.delete(bob, passkey.credentialId).error
      passkeys <- passkeyService.findByUser(ann)
    } yield {
      isNotFound(renameError)
      isNotFound(deleteError)
      passkeys mustBe List(passkey)
    }
  }
}

object PasskeyServiceImplSpec {
  private object UnavailablePasskeyDao extends PasskeyDao[ConnectionIO] {
    private def unavailable[A]: ConnectionIO[A] =
      new SQLException("connection lost").raiseError[ConnectionIO, A]

    override def insert(passkey: Passkey): ConnectionIO[Int] = unavailable
    override def findByCredentialId(credentialId: String): ConnectionIO[Option[Passkey]] = unavailable
    override def findByUserId(userId: String): ConnectionIO[List[Passkey]] = unavailable
    override def recordUse(
      credentialId: String,
      signatureCount: Long,
      backedUp: Boolean,
      usedAt: Instant
    ): ConnectionIO[Int] = unavailable
    override def rename(userId: String, credentialId: String, name: String): ConnectionIO[Int] = unavailable
    override def delete(userId: String, credentialId: String): ConnectionIO[Int] = unavailable
    override def deleteByUserId(userId: String): ConnectionIO[Int] = unavailable
  }
}
