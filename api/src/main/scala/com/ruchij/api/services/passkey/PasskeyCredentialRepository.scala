package com.ruchij.api.services.passkey

import com.ruchij.api.daos.passkey.models.Passkey
import com.ruchij.api.daos.user.models.User
import com.ruchij.api.services.passkey.PasskeyCredentialRepository.*
import com.yubico.webauthn.data.{AuthenticatorTransport, ByteArray, PublicKeyCredentialDescriptor}
import com.yubico.webauthn.{CredentialRepository, RegisteredCredential}

import java.nio.charset.StandardCharsets
import java.util.{Optional, Set as JavaSet}
import scala.annotation.nowarn
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/** Gives the WebAuthn library the rows that one ceremony needs. The library's interface is synchronous, so the rows are
  * loaded beforehand, instead of running queries from its callbacks. Its username is the user's email.
  */
class PasskeyCredentialRepository(users: List[User], passkeys: List[Passkey]) extends CredentialRepository {

  override def getCredentialIdsForUsername(username: String): JavaSet[PublicKeyCredentialDescriptor] =
    users
      .filter(_.email.value == username)
      .flatMap(user => passkeys.filter(_.userId == user.id))
      .map { passkey =>
        PublicKeyCredentialDescriptor
          .builder()
          .id(ByteArray.fromBase64Url(passkey.credentialId))
          .transports(transports(passkey))
          .build()
      }
      .toSet
      .asJava

  override def getUserHandleForUsername(username: String): Optional[ByteArray] =
    users.find(_.email.value == username).map(user => userHandle(user.id)).toJava

  override def getUsernameForUserHandle(handle: ByteArray): Optional[String] =
    users.find(user => userHandle(user.id) == handle).map(_.email.value).toJava

  override def lookup(credentialId: ByteArray, handle: ByteArray): Optional[RegisteredCredential] =
    registeredCredentials(credentialId).find(_.getUserHandle == handle).toJava

  override def lookupAll(credentialId: ByteArray): JavaSet[RegisteredCredential] =
    registeredCredentials(credentialId).toSet.asJava

  // The library marks its backup flags as deprecated only because they were added before the standard was final
  @nowarn("cat=deprecation")
  private def registeredCredentials(credentialId: ByteArray): List[RegisteredCredential] =
    passkeys.filter(_.credentialId == credentialId.getBase64Url).map { passkey =>
      RegisteredCredential
        .builder()
        .credentialId(credentialId)
        .userHandle(userHandle(passkey.userId))
        .publicKeyCose(ByteArray.fromBase64Url(passkey.publicKey))
        .signatureCount(passkey.signatureCount)
        .backupEligible(passkey.backupEligible)
        .backupState(passkey.backedUp)
        .build()
    }
}

object PasskeyCredentialRepository {
  def userHandle(userId: String): ByteArray = new ByteArray(userId.getBytes(StandardCharsets.UTF_8))

  private def transports(passkey: Passkey): JavaSet[AuthenticatorTransport] =
    passkey.transports.map(AuthenticatorTransport.of).toSet.asJava
}
