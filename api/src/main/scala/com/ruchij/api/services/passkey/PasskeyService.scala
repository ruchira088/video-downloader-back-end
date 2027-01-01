package com.ruchij.api.services.passkey

import com.ruchij.api.daos.passkey.models.Passkey
import com.ruchij.api.daos.user.models.User
import com.ruchij.api.services.authentication.AuthenticationService.{Password, Secret}
import com.ruchij.api.services.authentication.models.AuthenticationToken
import com.ruchij.api.services.passkey.models.CeremonyOptions
import io.circe.Json

/** Lets users add passkeys to their account, and sign in with them. Adding one and signing in each take two calls: the
  * first returns what the browser needs, and the second takes the browser's response.
  */
trait PasskeyService[F[_]] {
  def startLogin: F[CeremonyOptions]

  def finishLogin(ceremonyId: String, credential: Json): F[AuthenticationToken]

  /** A passkey outlives a password reset, so the user must have signed in recently with the session that the secret
    * belongs to, or give their password.
    */
  def startRegistration(user: User, secret: Secret, maybePassword: Option[Password]): F[CeremonyOptions]

  def finishRegistration(user: User, ceremonyId: String, name: String, credential: Json): F[Passkey]

  def findByUser(user: User): F[List[Passkey]]

  def rename(user: User, credentialId: String, name: String): F[Passkey]

  def delete(user: User, credentialId: String): F[Passkey]
}
