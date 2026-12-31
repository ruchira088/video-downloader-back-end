package com.ruchij.core.daos.resettoken.models

import java.time.Instant

final case class CredentialsResetToken(userId: String, createdAt: Instant, token: String)

object CredentialsResetToken {
  val Validity: java.time.Duration = java.time.Duration.ofHours(4)
}
