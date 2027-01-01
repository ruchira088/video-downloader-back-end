package com.ruchij.api.services.authentication

import cats.Monad
import cats.implicits.*
import com.ruchij.api.daos.credentials.models.Credentials
import com.ruchij.api.services.authentication.AuthenticationService.Secret
import com.ruchij.api.services.authentication.models.AuthenticationToken
import com.ruchij.api.services.authentication.models.AuthenticationToken.AuthenticationTokenKey
import com.ruchij.core.kv.KeySpacedKeyValueStore
import com.ruchij.core.types.{Clock, RandomGenerator}

import scala.concurrent.duration.FiniteDuration

/** Creates the session of a user who has proved their identity, whichever way they signed in. It is bound to their
  * current password, so resetting the password revokes it.
  */
class SessionIssuer[F[_]: Monad: Clock: RandomGenerator.Of[Secret]](
  keySpacedKeyValueStore: KeySpacedKeyValueStore[F, AuthenticationTokenKey, AuthenticationToken],
  sessionDuration: FiniteDuration
) {
  def issue(credentials: Credentials): F[AuthenticationToken] =
    for {
      timestamp <- Clock[F].timestamp
      secret <- RandomGenerator[F, Secret].generate

      authenticationToken = AuthenticationToken(
        credentials.userId,
        secret,
        timestamp.plusMillis(sessionDuration.toMillis),
        timestamp,
        0,
        credentials.lastUpdatedAt
      )
      _ <- keySpacedKeyValueStore.put(AuthenticationTokenKey(secret), authenticationToken)
    } yield authenticationToken
}
