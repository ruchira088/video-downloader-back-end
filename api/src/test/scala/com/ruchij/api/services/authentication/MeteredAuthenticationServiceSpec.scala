package com.ruchij.api.services.authentication

import cats.effect.IO
import com.ruchij.api.daos.user.models.{Email, User}
import com.ruchij.api.exceptions.AuthenticationException
import com.ruchij.api.services.authentication.AuthenticationService.{Password, Secret}
import com.ruchij.api.services.authentication.models.AuthenticationToken
import com.ruchij.core.monitoring.metrics.MicrometerMetrics
import com.ruchij.core.test.IOSupport.{error, runIO}
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.time.Instant

class MeteredAuthenticationServiceSpec extends AnyFlatSpec with Matchers with MockFactory {
  private val secret = Secret("secret")
  private val token = AuthenticationToken("user-id", secret, Instant.EPOCH, Instant.EPOCH, 0, Instant.EPOCH)

  "MeteredAuthenticationService" should "tell rejected credentials apart from errors" in runIO {
    val registry = new SimpleMeterRegistry()
    val delegate = mock[AuthenticationService[IO]]
    val authenticationService = new MeteredAuthenticationService[IO](new MicrometerMetrics[IO](registry), delegate)

    val user = null.asInstanceOf[User]
    val email = Email("user@example.com")
    val password = Password("password")

    (delegate.authenticate).expects(secret).returns(IO.pure((token, user)))
    (delegate.login)
      .expects(email, password)
      .returns(IO.raiseError(AuthenticationException("Invalid password")))
    (delegate.logout).expects(secret).returns(IO.raiseError(new RuntimeException("Redis is down")))

    def count(operation: String, outcome: String): Long =
      registry.get("auth").tags("operation", operation, "outcome", outcome).timer().count()

    for {
      authenticated <- authenticationService.authenticate(secret)
      _ <- authenticationService.login(email, password).error
      _ <- authenticationService.logout(secret).error
    } yield {
      authenticated mustBe (token, user)
      count("authenticate", "success") mustBe 1
      count("login", "rejected") mustBe 1
      count("logout", "error") mustBe 1
    }
  }
}
