package com.ruchij.api.services.authentication

import cats.effect.kernel.Async
import com.ruchij.api.daos.user.models.{Email, User}
import com.ruchij.api.exceptions.AuthenticationException
import com.ruchij.api.services.authentication.AuthenticationService.{Password, Secret}
import com.ruchij.api.services.authentication.models.AuthenticationToken
import com.ruchij.core.monitoring.metrics.Metrics.*
import com.ruchij.core.monitoring.metrics.{Metrics, TimerMetric}

class MeteredAuthenticationService[F[_]: Async](metrics: Metrics[F], delegate: AuthenticationService[F])
    extends AuthenticationService[F] {

  override def login(email: Email, password: Password): F[AuthenticationToken] =
    time("login")(delegate.login(email, password))

  override def authenticate(secret: Secret): F[(AuthenticationToken, User)] =
    time("authenticate")(delegate.authenticate(secret))

  override def logout(secret: Secret): F[User] =
    time("logout")(delegate.logout(secret))

  private def time[A](operation: String)(fa: F[A]): F[A] =
    metrics.timeClassified(MeteredAuthenticationService.Authentication, "operation" -> operation) {
      case _: AuthenticationException => "rejected"
      case _ => Outcomes.Error
    }(fa)
}

object MeteredAuthenticationService {
  private val Authentication =
    TimerMetric("auth", "Logging in and out, and authenticating requests", TimerMetric.LatencyBuckets)
}
