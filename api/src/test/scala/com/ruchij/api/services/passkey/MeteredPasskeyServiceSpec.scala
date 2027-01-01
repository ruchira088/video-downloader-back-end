package com.ruchij.api.services.passkey

import cats.effect.IO
import com.ruchij.api.daos.passkey.models.Passkey
import com.ruchij.api.daos.user.models.{Email, Role, User}
import com.ruchij.api.exceptions.{AuthenticationException, AuthorizationException, ResourceConflictException}
import com.ruchij.api.services.authentication.AuthenticationService.Secret
import com.ruchij.api.services.passkey.models.CeremonyOptions
import com.ruchij.core.exceptions.{ResourceNotFoundException, ValidationException}
import com.ruchij.core.monitoring.metrics.MicrometerMetrics
import com.ruchij.core.test.IOSupport.{error, runIO}
import io.circe.Json
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.time.Instant

class MeteredPasskeyServiceSpec extends AnyFlatSpec with Matchers with MockFactory {
  private val user = User("user-id", Instant.EPOCH, "Ann", "Lee", Email("user@example.com"), Role.User)
  private val secret = Secret("secret")
  private val options = CeremonyOptions("ceremony-id", Json.obj())
  private val passkey =
    Passkey("credential-id", "user-id", "key", 0, true, true, List.empty, "Laptop", Instant.EPOCH, None)

  private class Fixture {
    private val registry = new SimpleMeterRegistry()
    val delegate: PasskeyService[IO] = mock[PasskeyService[IO]]
    val passkeyService = new MeteredPasskeyService[IO](new MicrometerMetrics[IO](registry), delegate)

    def count(operation: String, outcome: String): Long =
      registry.get("passkeys").tags("operation", operation, "outcome", outcome).timer().count()
  }

  "MeteredPasskeyService" should "time the operations that succeed and return their results" in runIO {
    val fixture = new Fixture
    import fixture.*

    (() => delegate.startLogin).expects().returns(IO.pure(options))
    (delegate.startRegistration).expects(user, secret, None).returns(IO.pure(options))
    (delegate.finishRegistration).expects(user, "ceremony-id", "Laptop", Json.Null).returns(IO.pure(passkey))
    (delegate.findByUser).expects(user).returns(IO.pure(List(passkey)))

    for {
      loginOptions <- passkeyService.startLogin
      registrationOptions <- passkeyService.startRegistration(user, secret, None)
      registered <- passkeyService.finishRegistration(user, "ceremony-id", "Laptop", Json.Null)
      passkeys <- passkeyService.findByUser(user)
    } yield {
      loginOptions mustBe options
      registrationOptions mustBe options
      registered mustBe passkey
      passkeys mustBe List(passkey)

      List("start-login", "start-registration", "finish-registration", "list").map(count(_, "success")) mustBe
        List(1, 1, 1, 1)
    }
  }

  it should "count requests that were turned down as rejected" in runIO {
    val fixture = new Fixture
    import fixture.*

    (delegate.finishLogin)
      .expects("ceremony-id", Json.Null)
      .returns(IO.raiseError(AuthenticationException("Unable to sign in with this passkey")))
    (delegate.startRegistration)
      .expects(user, secret, None)
      .returns(IO.raiseError(AuthorizationException("Enter your password to add a passkey")))
    (delegate.finishRegistration)
      .expects(user, "ceremony-id", "Laptop", Json.Null)
      .returns(IO.raiseError(ResourceConflictException("This passkey has already been added")))
    (delegate.rename)
      .expects(user, "credential-id", "")
      .returns(IO.raiseError(ValidationException("The name must have 1 to 100 characters")))
    (delegate.delete)
      .expects(user, "credential-id")
      .returns(IO.raiseError(ResourceNotFoundException("Passkey not found")))

    for {
      _ <- passkeyService.finishLogin("ceremony-id", Json.Null).error
      _ <- passkeyService.startRegistration(user, secret, None).error
      _ <- passkeyService.finishRegistration(user, "ceremony-id", "Laptop", Json.Null).error
      _ <- passkeyService.rename(user, "credential-id", "").error
      _ <- passkeyService.delete(user, "credential-id").error
    } yield List("finish-login", "start-registration", "finish-registration", "rename", "delete")
      .map(count(_, "rejected")) mustBe List(1, 1, 1, 1, 1)
  }

  it should "count anything else as an error" in runIO {
    val fixture = new Fixture
    import fixture.*

    (() => delegate.startLogin).expects().returns(IO.raiseError(new RuntimeException("Redis is down")))

    passkeyService.startLogin.error.map(_ => count("start-login", "error") mustBe 1)
  }
}
