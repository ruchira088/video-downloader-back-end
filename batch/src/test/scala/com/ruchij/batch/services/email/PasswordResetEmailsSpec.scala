package com.ruchij.batch.services.email

import cats.{Foldable, Functor, ~>}
import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import com.ruchij.core.daos.resettoken.CredentialsResetTokenDao
import com.ruchij.core.daos.resettoken.models.CredentialsResetToken
import com.ruchij.core.messaging.Subscriber
import com.ruchij.core.messaging.models.PasswordResetRequested
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.types.Clock
import fs2.Stream
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers
import java.time.Instant

class PasswordResetEmailsSpec extends AnyFlatSpec with Matchers {
  private given clock: Clock[IO] = new Clock[IO] { def timestamp: IO[Instant] = IO.realTimeInstant }
  private given transaction: (IO ~> IO) = cats.arrow.FunctionK.id[IO]

  private def run(
    failures: Int,
    ageSeconds: Long = 0,
    error: Throwable = new RuntimeException("SMTP unavailable")
  ): IO[(Boolean, List[String])] =
    TestControl.executeEmbed {
      for {
        now <- clock.timestamp
        events <- Ref.of[IO, List[String]](Nil)
        request = PasswordResetRequested("alice@example.org", "request", now.minusSeconds(ageSeconds))
        subscriber = new Subscriber[IO, PasswordResetRequested] {
          type C[X] = X
          def subscribe(groupId: String) = Stream.emit(request)
          def extractValue(value: PasswordResetRequested) = value
          def commit[H[_]: Foldable: Functor](values: H[PasswordResetRequested]) = events.update(_ :+ "commit")
        }
        dao = new CredentialsResetTokenDao[IO] {
          def issue(message: PasswordResetRequested, token: String, at: Instant) =
            events.update(_ :+ "issue").as(Option(CredentialsResetToken("alice", at, token)))
          def markDelivered(reset: CredentialsResetToken) = events.update(_ :+ "sent").as(1)
          def find(userId: String, token: String) = IO.raiseError(new AssertionError("unexpected lookup"))
          def delete(userId: String, token: String) = events.update(_ :+ "delete").as(1)
        }
        mail = new EmailService[IO] {
          def send(to: String, subject: String, body: EmailBody) =
            events.modify(log => (log :+ body.text, log.count(_.contains("token=")))).flatMap { attempts =>
              if (attempts < failures) IO.raiseError(error) else IO.unit
            }
        }
        outcome <- PasswordResetEmails.stream(subscriber, dao, mail, "https://example.org/reset").compile.drain.attempt
        log <- events.get
      } yield (outcome.isRight, log)
    }

  "Password reset delivery" should "retry the same link and record delivery before committing" in runIO {
    run(1).map { case (success, log) =>
      success mustBe true
      log(1) must include("token=")
      log mustBe List("issue", log(1), log(1), "sent", "commit")
    }
  }

  it should "leave a failed send uncommitted for redelivery" in runIO {
    run(3).map { case (success, log) =>
      success mustBe false
      log mustBe List("issue", log(1), log(1), log(1))
    }
  }

  it should "discard an invalid recipient without blocking later requests" in runIO {
    run(1, error = new jakarta.mail.internet.AddressException()).map { case (success, log) =>
      success mustBe true
      log mustBe List("issue", log(1), "delete", "commit")
    }
  }

  it should "acknowledge expired requests without creating tokens" in runIO {
    run(0, 14400).map(_ mustBe (true, List("commit")))
  }
}
