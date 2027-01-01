package com.ruchij.api.daos.passkey

import com.ruchij.api.daos.passkey.models.Passkey
import com.ruchij.core.daos.doobie.DoobieCustomMappings.{instantGet, instantPut}
import doobie.free.connection.ConnectionIO
import doobie.generic.auto.*
import doobie.implicits.toSqlInterpolator
import doobie.util.fragment.Fragment
import doobie.util.meta.Meta

import java.time.Instant

object DoobiePasskeyDao extends PasskeyDao[ConnectionIO] {
  private val TransportSeparator = ","

  private given transportsMeta: Meta[List[String]] =
    Meta[String].timap(_.split(TransportSeparator).toList.filter(_.nonEmpty))(_.mkString(TransportSeparator))

  private val SelectQuery: Fragment =
    fr"""
      SELECT credential_id, user_id, public_key, signature_count, backup_eligible, backed_up, transports, name,
          created_at, last_used_at
        FROM passkey
    """

  override def insert(passkey: Passkey): ConnectionIO[Int] =
    sql"""
      INSERT INTO passkey (
        credential_id, user_id, public_key, signature_count, backup_eligible, backed_up, transports, name, created_at,
        last_used_at
      )
      VALUES (
        ${passkey.credentialId}, ${passkey.userId}, ${passkey.publicKey}, ${passkey.signatureCount},
        ${passkey.backupEligible}, ${passkey.backedUp}, ${passkey.transports}, ${passkey.name}, ${passkey.createdAt},
        ${passkey.lastUsedAt}
      )
    """.update.run

  override def findByCredentialId(credentialId: String): ConnectionIO[Option[Passkey]] =
    (SelectQuery ++ fr"WHERE credential_id = $credentialId").query[Passkey].option

  override def findByUserId(userId: String): ConnectionIO[List[Passkey]] =
    (SelectQuery ++ fr"WHERE user_id = $userId ORDER BY created_at, credential_id").query[Passkey].to[List]

  override def recordUse(
    credentialId: String,
    signatureCount: Long,
    backedUp: Boolean,
    usedAt: Instant
  ): ConnectionIO[Int] =
    sql"""
      UPDATE passkey
        SET signature_count = $signatureCount, backed_up = $backedUp, last_used_at = $usedAt
        WHERE credential_id = $credentialId
    """.update.run

  override def rename(userId: String, credentialId: String, name: String): ConnectionIO[Int] =
    sql"UPDATE passkey SET name = $name WHERE user_id = $userId AND credential_id = $credentialId".update.run

  override def delete(userId: String, credentialId: String): ConnectionIO[Int] =
    sql"DELETE FROM passkey WHERE user_id = $userId AND credential_id = $credentialId".update.run

  override def deleteByUserId(userId: String): ConnectionIO[Int] =
    sql"DELETE FROM passkey WHERE user_id = $userId".update.run
}
