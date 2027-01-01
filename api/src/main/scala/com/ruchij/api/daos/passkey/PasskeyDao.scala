package com.ruchij.api.daos.passkey

import com.ruchij.api.daos.passkey.models.Passkey

import java.time.Instant

trait PasskeyDao[F[_]] {
  def insert(passkey: Passkey): F[Int]

  def findByCredentialId(credentialId: String): F[Option[Passkey]]

  /** The user's passkeys, oldest first */
  def findByUserId(userId: String): F[List[Passkey]]

  def recordUse(credentialId: String, signatureCount: Long, backedUp: Boolean, usedAt: Instant): F[Int]

  def rename(userId: String, credentialId: String, name: String): F[Int]

  def delete(userId: String, credentialId: String): F[Int]

  def deleteByUserId(userId: String): F[Int]
}
