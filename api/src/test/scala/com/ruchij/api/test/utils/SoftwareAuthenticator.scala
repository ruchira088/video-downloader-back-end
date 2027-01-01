package com.ruchij.api.test.utils

import com.yubico.webauthn.RegisteredCredential
import com.yubico.webauthn.data.ByteArray
import io.circe.Json
import io.circe.syntax.EncoderOps

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.{KeyPair, KeyPairGenerator, MessageDigest, SecureRandom, Signature}

/** Plays the part of a browser and its authenticator, returning what `credential.toJSON()` does in a browser. A synced
  * authenticator always reports a signature count of 0, as passkey providers do, and others count up.
  */
final class SoftwareAuthenticator(origin: String, rpId: String, synced: Boolean = true) {
  import SoftwareAuthenticator.*

  private val rawCredentialId: Array[Byte] = {
    val bytes = new Array[Byte](32)
    new SecureRandom().nextBytes(bytes)
    bytes
  }

  private val keyPair: KeyPair = newKeyPair()
  private var registeredUserHandle: String = ""
  private var signatureCount: Int = 0

  val credentialId: String = new ByteArray(rawCredentialId).getBase64Url

  def resetSignatureCount(): Unit = signatureCount = 0

  def register(options: Json, userVerified: Boolean = true, origin: String = origin): Json = {
    registeredUserHandle = options.hcursor.downField("user").get[String]("id").fold(throw _, identity)

    val publicKey = coseKey(keyPair.getPublic.asInstanceOf[ECPublicKey])
    val attestedCredential =
      new Array[Byte](16) ++ ByteBuffer.allocate(2).putShort(rawCredentialId.length.toShort).array() ++
        rawCredentialId ++ publicKey
    val authenticatorData = authData(rpId, userVerified, AttestedCredentialFlag) ++ attestedCredential

    val attestationObject =
      Array(0xa3.toByte) ++ cborText("fmt") ++ cborText("none") ++ cborText("attStmt") ++ Array(0xa0.toByte) ++
        cborText("authData") ++ cborBytes(authenticatorData)

    credential(
      Json.obj(
        "clientDataJSON" -> encoded(clientData("webauthn.create", options, origin)),
        "attestationObject" -> encoded(attestationObject),
        "authenticatorData" -> encoded(authenticatorData),
        "publicKey" -> encoded(keyPair.getPublic.getEncoded),
        "publicKeyAlgorithm" -> (-7).asJson,
        "transports" -> List("hybrid", "internal").asJson
      ),
      Json.obj("credProps" -> Json.obj("rk" -> true.asJson))
    )
  }

  def signIn(
    options: Json,
    userVerified: Boolean = true,
    userHandle: Option[String] = None,
    origin: String = origin,
    rpId: String = rpId,
    signingKey: KeyPair = keyPair
  ): Json = {
    if (!synced) signatureCount += 1

    val authenticatorData = authData(rpId, userVerified, 0)
    val clientDataJson = clientData("webauthn.get", options, origin)

    val signature = Signature.getInstance("SHA256withECDSA")
    signature.initSign(signingKey.getPrivate)
    signature.update(authenticatorData ++ sha256(clientDataJson))

    credential(
      Json.obj(
        "clientDataJSON" -> encoded(clientDataJson),
        "authenticatorData" -> encoded(authenticatorData),
        "signature" -> encoded(signature.sign()),
        "userHandle" -> userHandle.getOrElse(registeredUserHandle).asJson
      ),
      Json.obj()
    )
  }

  private def credential(response: Json, extensionResults: Json): Json =
    Json.obj(
      "id" -> credentialId.asJson,
      "rawId" -> credentialId.asJson,
      "type" -> "public-key".asJson,
      "authenticatorAttachment" -> "platform".asJson,
      "clientExtensionResults" -> extensionResults,
      "response" -> response
    )

  private def authData(rpId: String, userVerified: Boolean, extraFlags: Int): Array[Byte] = {
    val flags =
      UserPresentFlag | (if (userVerified) UserVerifiedFlag else 0) | (if (synced) BackupFlags else 0) | extraFlags

    sha256(rpId.getBytes(StandardCharsets.UTF_8)) ++ Array(flags.toByte) ++
      ByteBuffer.allocate(4).putInt(signatureCount).array()
  }
}

object SoftwareAuthenticator {
  private val UserPresentFlag = 0x01
  private val UserVerifiedFlag = 0x04
  private val BackupFlags = 0x08 | 0x10 // Backup eligible, and backed up
  private val AttestedCredentialFlag = 0x40

  def newKeyPair(): KeyPair = {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(new ECGenParameterSpec("secp256r1"))
    generator.generateKeyPair()
  }

  def encode(bytes: Array[Byte]): String = new ByteArray(bytes).getBase64Url

  private def encoded(bytes: Array[Byte]): Json = encode(bytes).asJson

  private def sha256(bytes: Array[Byte]): Array[Byte] = MessageDigest.getInstance("SHA-256").digest(bytes)

  private def clientData(ceremonyType: String, options: Json, origin: String): Array[Byte] =
    Json
      .obj(
        "type" -> ceremonyType.asJson,
        "challenge" -> options.hcursor.get[String]("challenge").fold(throw _, identity).asJson,
        "origin" -> origin.asJson,
        "crossOrigin" -> false.asJson
      )
      .noSpaces
      .getBytes(StandardCharsets.UTF_8)

  private def coseKey(publicKey: ECPublicKey): Array[Byte] = {
    def coordinate(value: java.math.BigInteger): Array[Byte] =
      value.toByteArray.takeRight(32).reverse.padTo(32, 0.toByte).reverse

    RegisteredCredential
      .builder()
      .credentialId(new ByteArray(Array.empty[Byte]))
      .userHandle(new ByteArray(Array.empty[Byte]))
      .publicKeyEs256Raw(
        new ByteArray(
          Array(0x04.toByte) ++ coordinate(publicKey.getW.getAffineX) ++ coordinate(publicKey.getW.getAffineY)
        )
      )
      .build()
      .getPublicKeyCose
      .getBytes
  }

  // The lengths used here are below 24 for text, and below 65,536 for bytes
  private def cborText(text: String): Array[Byte] =
    Array((0x60 | text.length).toByte) ++ text.getBytes(StandardCharsets.UTF_8)

  private def cborBytes(bytes: Array[Byte]): Array[Byte] =
    Array(0x59.toByte) ++ ByteBuffer.allocate(2).putShort(bytes.length.toShort).array() ++ bytes
}
