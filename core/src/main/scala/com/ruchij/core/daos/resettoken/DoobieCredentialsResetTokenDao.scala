package com.ruchij.core.daos.resettoken

import com.ruchij.core.daos.doobie.DoobieCustomMappings.{instantGet, instantPut}
import com.ruchij.core.daos.resettoken.models.CredentialsResetToken
import com.ruchij.core.messaging.models.PasswordResetRequested
import java.time.Instant
import cats.implicits.*
import doobie.free.connection.ConnectionIO
import doobie.generic.auto.*
import doobie.implicits.toSqlInterpolator

object DoobieCredentialsResetTokenDao extends CredentialsResetTokenDao[ConnectionIO] {

  private def digest(token: String): String =
    java.util.HexFormat
      .of()
      .formatHex(
        java.security.MessageDigest
          .getInstance("SHA-256")
          .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      )

  override def issue(
    request: PasswordResetRequested,
    token: String,
    now: Instant
  ): ConnectionIO[Option[CredentialsResetToken]] = {
    val hash = digest(token)
    // The request timestamp prevents replay after a password change or re-registration. A pending request can
    // resume after a worker dies, but a completed request never replaces the token already in the user's inbox.
    val reserve = sql"""
      INSERT INTO credentials_reset_token AS previous (user_id, created_at, token, request_id, requested_at, delivered)
        SELECT u.id, $now, $hash, ${request.requestId}, ${request.requestedAt}, FALSE
        FROM api_user u JOIN credentials c ON c.user_id = u.id
        WHERE u.email = ${request.email} AND c.last_updated_at < ${request.requestedAt}
      ON CONFLICT (user_id) DO UPDATE SET
        created_at = EXCLUDED.created_at, token = EXCLUDED.token, request_id = EXCLUDED.request_id,
        requested_at = EXCLUDED.requested_at, delivered = FALSE
      WHERE (previous.request_id = EXCLUDED.request_id AND NOT previous.delivered
             AND previous.created_at <= EXCLUDED.created_at - INTERVAL '2 minutes')
         OR (previous.request_id <> EXCLUDED.request_id AND previous.requested_at < EXCLUDED.requested_at
             AND previous.created_at <= EXCLUDED.created_at - INTERVAL '1 minute')
      RETURNING user_id
    """.query[String].option

    // A second consumer must not acknowledge an in-flight delivery on behalf of the original worker.
    // Leave it uncommitted until the first worker finishes or its two-minute reservation expires.
    reserve.flatMap {
      case Some(userId) => Option(CredentialsResetToken(userId, now, token)).pure[ConnectionIO]
      case None =>
        sql"""SELECT EXISTS (
          SELECT 1 FROM credentials_reset_token r JOIN api_user u ON r.user_id = u.id
          WHERE u.email = ${request.email} AND r.request_id = ${request.requestId} AND NOT r.delivered
        )""".query[Boolean].unique.flatMap {
          case true =>
            new IllegalStateException("Password reset delivery in progress")
              .raiseError[ConnectionIO, Option[CredentialsResetToken]]
          case false => Option.empty[CredentialsResetToken].pure[ConnectionIO]
        }
    }
  }

  override def markDelivered(reset: CredentialsResetToken): ConnectionIO[Int] =
    sql"""UPDATE credentials_reset_token SET delivered = TRUE
          WHERE user_id = ${reset.userId} AND token = ${digest(reset.token)}""".update.run

  override def find(userId: String, token: String): ConnectionIO[Option[CredentialsResetToken]] =
    sql"SELECT user_id, created_at, token FROM credentials_reset_token WHERE user_id = $userId AND token = ${digest(token)}"
      .query[CredentialsResetToken]
      .option
      .map(_.map(_.copy(token = token)))

  override def delete(userId: String, token: String): ConnectionIO[Int] =
    sql"DELETE FROM credentials_reset_token WHERE user_id = $userId AND token = ${digest(token)}".update.run
}
