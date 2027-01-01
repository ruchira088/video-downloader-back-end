package com.ruchij.api.services.passkey

import cats.effect.kernel.Async
import com.ruchij.api.daos.passkey.models.Passkey
import com.ruchij.api.daos.user.models.User
import com.ruchij.api.exceptions.{AuthenticationException, AuthorizationException, ResourceConflictException}
import com.ruchij.api.services.authentication.AuthenticationService.{Password, Secret}
import com.ruchij.api.services.authentication.models.AuthenticationToken
import com.ruchij.api.services.passkey.models.CeremonyOptions
import com.ruchij.core.exceptions.{ResourceNotFoundException, ValidationException}
import com.ruchij.core.monitoring.metrics.Metrics.*
import com.ruchij.core.monitoring.metrics.{Metrics, TimerMetric}
import io.circe.Json

class MeteredPasskeyService[F[_]: Async](metrics: Metrics[F], delegate: PasskeyService[F]) extends PasskeyService[F] {

  override def startLogin: F[CeremonyOptions] =
    time("start-login")(delegate.startLogin)

  override def finishLogin(ceremonyId: String, credential: Json): F[AuthenticationToken] =
    time("finish-login")(delegate.finishLogin(ceremonyId, credential))

  override def startRegistration(user: User, secret: Secret, maybePassword: Option[Password]): F[CeremonyOptions] =
    time("start-registration")(delegate.startRegistration(user, secret, maybePassword))

  override def finishRegistration(user: User, ceremonyId: String, name: String, credential: Json): F[Passkey] =
    time("finish-registration")(delegate.finishRegistration(user, ceremonyId, name, credential))

  override def findByUser(user: User): F[List[Passkey]] =
    time("list")(delegate.findByUser(user))

  override def rename(user: User, credentialId: String, name: String): F[Passkey] =
    time("rename")(delegate.rename(user, credentialId, name))

  override def delete(user: User, credentialId: String): F[Passkey] =
    time("delete")(delegate.delete(user, credentialId))

  private def time[A](operation: String)(fa: F[A]): F[A] =
    metrics.timeClassified(MeteredPasskeyService.Passkeys, "operation" -> operation) {
      case _: AuthenticationException | _: AuthorizationException | _: ValidationException |
          _: ResourceConflictException | _: ResourceNotFoundException =>
        "rejected"
      case _ => Outcomes.Error
    }(fa)
}

object MeteredPasskeyService {
  private val Passkeys =
    TimerMetric("passkeys", "Signing in with passkeys, and managing them", TimerMetric.LatencyBuckets)
}
