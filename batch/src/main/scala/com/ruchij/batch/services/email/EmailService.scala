package com.ruchij.batch.services.email

import cats.effect.{Async, Resource, Sync}
import com.ruchij.batch.config.EmailConfiguration
import jakarta.mail.{Message, Session, Transport}
import jakarta.mail.internet.{InternetAddress, MimeBodyPart, MimeMessage, MimeMultipart}
import software.amazon.awssdk.services.sesv2.SesV2AsyncClient
import java.util.Properties

final case class EmailBody(text: String, html: String) {
  override def toString: String = "EmailBody(<redacted>)"
}

trait EmailService[F[_]] {
  def send(to: String, subject: String, body: EmailBody): F[Unit]
}

object EmailService {
  def create[F[_]: Async](config: EmailConfiguration): Resource[F, EmailService[F]] =
    config.provider match {
      case "mailpit" => Resource.eval(mailpit(config))
      case "ses" => SesEmailService.create(config, SesV2AsyncClient.builder())
      case _ =>
        Resource.eval(Async[F].raiseError(new IllegalArgumentException("EMAIL_PROVIDER must be ses or mailpit")))
    }

  private[email] def address(value: String): InternetAddress = {
    require(!value.exists(_.isControl), "Invalid email address")
    val result = new InternetAddress(value, true)
    require(result.getAddress == value && !result.isGroup, "Expected a single mailbox")
    result
  }

  private def mailpit[F[_]: Sync](config: EmailConfiguration): F[EmailService[F]] = Sync[F].delay {
    val properties = new Properties()
    def set(key: String, value: String): Unit = {
      val _ = properties.setProperty(s"mail.smtp.$key", value)
    }
    set("connectiontimeout", "5000")
    set("timeout", "10000")
    set("writetimeout", "10000")
    set("host", config.mailpitHost)
    set("port", config.mailpitPort.toString)
    val session = Session.getInstance(properties)
    val sender = address(config.sender)
    new EmailService[F] {
      override def send(to: String, subject: String, body: EmailBody): F[Unit] = Sync[F].blocking {
        val message = new MimeMessage(session)
        message.setFrom(sender)
        message.setRecipient(Message.RecipientType.TO, address(to))
        message.setSubject(subject, "UTF-8")
        val alternatives = new MimeMultipart("alternative")
        val plain = new MimeBodyPart()
        plain.setText(body.text, "UTF-8")
        alternatives.addBodyPart(plain)
        val html = new MimeBodyPart()
        html.setText(body.html, "UTF-8", "html")
        alternatives.addBodyPart(html)
        message.setContent(alternatives)
        Transport.send(message)
      }
    }
  }
}
