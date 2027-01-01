package com.ruchij.batch.services.email

import cats.effect.{Async, Resource}
import cats.implicits.*
import com.ruchij.batch.config.EmailConfiguration
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.retries.StandardRetryStrategy
import software.amazon.awssdk.services.sesv2.{SesV2AsyncClient, SesV2AsyncClientBuilder}
import software.amazon.awssdk.services.sesv2.model.{Body, Content, Destination, EmailContent, Message, SendEmailRequest}

import java.time.Duration

private[email] final class SesEmailService[F[_]: Async](client: SesV2AsyncClient, sender: String)
    extends EmailService[F] {
  private def text(value: String): Content = Content.builder().charset("UTF-8").data(value).build()

  override def send(to: String, subject: String, body: EmailBody): F[Unit] =
    Async[F]
      .fromCompletableFuture(Async[F].delay {
        val recipient = EmailService.address(to).getAddress
        val message = Message
          .builder()
          .subject(text(subject))
          .body(Body.builder().text(text(body.text)).html(text(body.html)).build())
          .build()
        val request = SendEmailRequest
          .builder()
          .fromEmailAddress(sender)
          .destination(Destination.builder().toAddresses(recipient).build())
          .content(EmailContent.builder().simple(message).build())
          .build()
        client.sendEmail(request)
      })
      .void
}

private[email] object SesEmailService {
  def create[F[_]: Async](
    config: EmailConfiguration,
    builder: => SesV2AsyncClientBuilder
  ): Resource[F, EmailService[F]] =
    Resource
      .fromAutoCloseable(Async[F].blocking {
        require(config.resetUrl.startsWith("https://"), "SES requires an HTTPS password reset URL")
        require(EmailService.address(config.sender).getAddress != "no-reply@localhost", "Set EMAIL_SENDER for SES")
        // The worker retries the same link. Keep one AWS call per attempt and use the SDK's default credentials chain.
        val overrides = ClientOverrideConfiguration
          .builder()
          .apiCallTimeout(Duration.ofSeconds(15))
          .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())
          .build()
        builder.region(Region.of(config.sesRegion)).overrideConfiguration(overrides).build()
      })
      .map(client => new SesEmailService[F](client, config.sender))
}
