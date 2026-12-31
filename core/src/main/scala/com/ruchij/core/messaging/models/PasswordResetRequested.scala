package com.ruchij.core.messaging.models

import java.time.Instant

final case class PasswordResetRequested(email: String, requestId: String, requestedAt: Instant) {
  override def toString: String = s"PasswordResetRequested($requestId)"
}
