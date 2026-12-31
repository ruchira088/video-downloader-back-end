package com.ruchij.core.daos.resettoken

import com.ruchij.core.daos.resettoken.models.CredentialsResetToken
import com.ruchij.core.messaging.models.PasswordResetRequested
import java.time.Instant

trait CredentialsResetTokenDao[F[_]] {

  /** Reserves delivery for the current request. Unknown accounts, completed requests and superseded links return None.
    */
  def issue(request: PasswordResetRequested, token: String, now: Instant): F[Option[CredentialsResetToken]]

  def markDelivered(reset: CredentialsResetToken): F[Int]

  def find(userId: String, token: String): F[Option[CredentialsResetToken]]

  def delete(userId: String, token: String): F[Int]
}
