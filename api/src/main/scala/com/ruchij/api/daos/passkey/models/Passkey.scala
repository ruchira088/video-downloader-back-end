package com.ruchij.api.daos.passkey.models

import java.time.Instant

/** A WebAuthn credential of a user. The credential ID and the public key (in COSE format) are base64url without
  * padding, as WebAuthn's JSON has them.
  */
final case class Passkey(
  credentialId: String,
  userId: String,
  publicKey: String,
  signatureCount: Long,
  backupEligible: Boolean,
  backedUp: Boolean,
  transports: List[String],
  name: String,
  createdAt: Instant,
  lastUsedAt: Option[Instant]
)
