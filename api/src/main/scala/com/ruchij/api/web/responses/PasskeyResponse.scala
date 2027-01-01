package com.ruchij.api.web.responses

import com.ruchij.api.daos.passkey.models.Passkey

import java.time.Instant

final case class PasskeyResponse(id: String, name: String, createdAt: Instant, lastUsedAt: Option[Instant])

object PasskeyResponse {
  def from(passkey: Passkey): PasskeyResponse =
    PasskeyResponse(passkey.credentialId, passkey.name, passkey.createdAt, passkey.lastUsedAt)
}
