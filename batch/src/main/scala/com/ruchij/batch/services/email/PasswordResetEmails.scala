package com.ruchij.batch.services.email

import cats.~>
import cats.effect.Async
import cats.implicits.*
import com.ruchij.core.daos.resettoken.CredentialsResetTokenDao
import com.ruchij.core.daos.resettoken.models.CredentialsResetToken
import com.ruchij.core.logging.Logger
import com.ruchij.core.messaging.Subscriber
import com.ruchij.core.messaging.models.PasswordResetRequested
import com.ruchij.core.types.{Clock, RandomGenerator}
import fs2.Stream
import jakarta.mail.SendFailedException
import jakarta.mail.internet.AddressException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID
import scala.concurrent.duration.*
import scala.io.Source
import scala.util.Using

object PasswordResetEmails {
  private val logger = Logger[PasswordResetEmails.type]
  val GroupId = "password-reset-emails"

  private val hours = CredentialsResetToken.Validity.toHours
  private lazy val template = Using
    .resource(Source.fromResource("password-reset-email.html"))(_.mkString)
    .replace("{{hours}}", hours.toString)

  private[email] def body(link: String): EmailBody = {
    val escaped = link.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    EmailBody(
      s"""Use this link to choose a new password for Video Downloader:
         |
         |$link
         |
         |This link expires in $hours hours and can be used once.
         |If you didn't request a password reset, you can ignore this email.""".stripMargin,
      template.replace("{{link}}", escaped)
    )
  }

  private def invalidRecipient(error: Throwable): Boolean = error match {
    case _: AddressException | _: IllegalArgumentException => true
    case failed: SendFailedException => Option(failed.getInvalidAddresses).exists(_.nonEmpty)
    case _ => false
  }

  def stream[F[_]: Async: Clock, G[_]](
    subscriber: Subscriber[F, PasswordResetRequested],
    dao: CredentialsResetTokenDao[G],
    mail: EmailService[F],
    resetUrl: String
  )(using transaction: G ~> F): Stream[F, Unit] = {
    def deliver(request: PasswordResetRequested): F[Unit] =
      for {
        now <- Clock[F].timestamp
        token <- RandomGenerator[F, UUID].generate.map(_.toString)
        reset <-
          if (request.requestedAt.plus(CredentialsResetToken.Validity).isAfter(now))
            transaction(dao.issue(request, token, now))
          else Async[F].pure(Option.empty[CredentialsResetToken])
        _ <- reset.traverse_ { reset =>
          val link =
            s"$resetUrl#userId=${URLEncoder.encode(reset.userId, UTF_8)}&token=${URLEncoder.encode(reset.token, UTF_8)}"
          val send = mail.send(request.email, "Reset your Video Downloader password", body(link))

          // Retry the same message and link. Never include provider exceptions (which may contain the recipient) in logs.
          Stream
            .retry(send, 1.second, _ * 2, 3, error => !invalidRecipient(error))
            .compile
            .drain
            .attempt
            .flatMap {
              case Right(_) => transaction(dao.markDelivered(reset)).void
              case Left(error) if invalidRecipient(error) =>
                logger.warn[F](s"Invalid mailbox for password reset request ${request.requestId}") *>
                  transaction(dao.delete(reset.userId, reset.token)).void
              case Left(_) =>
                Async[F].raiseError[Unit](
                  new RuntimeException(s"Password reset delivery failed for ${request.requestId}")
                )
            }
        }
      } yield ()

    // Sequential processing prevents a later Kafka offset from acknowledging an earlier failed delivery.
    subscriber.subscribe(GroupId).evalMap { record =>
      deliver(subscriber.extractValue(record)) *> subscriber.commit(List(record))
    }
  }
}
