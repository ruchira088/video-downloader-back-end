package com.ruchij.development

import cats.effect.{IO, Resource}
import com.comcast.ip4s.{ipv4, port}
import com.ruchij.api.ApiApp
import com.ruchij.api.config.{ApiServiceConfiguration, AuthenticationConfiguration, HttpConfiguration}
import com.ruchij.batch.BatchApp
import com.ruchij.batch.config.{BatchServiceConfiguration, WorkerConfiguration}
import com.ruchij.batch.external.containers.MailpitContainer
import com.ruchij.core.config.*
import com.ruchij.core.external.CoreResourcesProvider
import com.ruchij.core.external.containers.{PostgresContainer, RedisContainer}
import com.ruchij.core.messaging.PubSub.PubsubType
import com.ruchij.core.monitoring.metrics.Metrics
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.utils.Clients
import com.ruchij.migration.MigrationApp
import fs2.io.file.Files
import io.circe.Json
import org.http4s.circe.CirceEntityEncoder.*
import org.http4s.implicits.*
import org.http4s.{Method, Request, Status}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.time.LocalTime
import scala.concurrent.duration.*

class PasswordResetSpec extends AnyFlatSpec with Matchers {
  "A request published before batch starts" should "deliver a usable single-use reset link through Mailpit" in runIO {
    val resources = for {
      mailpit <- MailpitContainer.create[IO]
      redis <- RedisContainer.create[IO]
      db <- PostgresContainer.create[IO]
      _ <- Resource.eval(MigrationApp.migration[IO](CoreResourcesProvider.migrationServiceConfiguration(db)))
      dir <- Files[IO].tempDirectory
      storage = StorageConfiguration(dir.resolve("videos").toString, dir.resolve("images").toString, Nil)
      messaging = PubsubConfiguration(PubsubType.Doobie, None, None, Some(db))
      renderer = SpaSiteRendererConfiguration(uri"http://localhost:1")
      sentry = SentryConfiguration(None, "test", 1.0)
      api = ApiServiceConfiguration(
        HttpConfiguration(ipv4"127.0.0.1", port"8000", None),
        storage,
        db,
        redis,
        AuthenticationConfiguration(1.day),
        messaging,
        renderer,
        sentry,
        None
      )
      batch = BatchServiceConfiguration(
        storage,
        WorkerConfiguration(1, LocalTime.MIDNIGHT, LocalTime.MIDNIGHT, "reset-test"),
        db,
        messaging,
        redis,
        renderer,
        sentry,
        None,
        emailConfiguration = mailpit.config
      )
      app <- ApiApp.create[IO](api, Metrics.noOp[IO])
      client <- Clients.create[IO](None)
    } yield (app, batch, client, mailpit)

    resources.use { case (app, batch, client, mailpit) =>
      import org.http4s.circe.CirceEntityDecoder.given
      def messageId: IO[String] =
        client.expect[Json](s"${mailpit.inbox}/api/v1/messages").flatMap { json =>
          json.hcursor.downField("messages").downArray.get[String]("ID").toOption match {
            case Some(id) => IO.pure(id)
            case None => IO.sleep(100.millis) *> messageId
          }
        }

      def request(email: String) = app.run(
        Request[IO](Method.PUT, uri"/users/forgot-password")
          .withEntity(Json.obj("email" -> Json.fromString(email)))
      )
      for {
        unknown <- request("missing@example.com")
        known <- request("me@ruchij.com")
        unknownBody <- unknown.as[Json]
        knownBody <- known.as[Json]
        _ <- IO.delay {
          known.status mustBe Status.Ok
          unknown.status mustBe known.status
          knownBody mustBe unknownBody
        }

        id <- BatchApp.program[IO](batch, Metrics.noOp[IO]).use { scheduler =>
          scheduler.init *> scheduler.run.compile.drain.background.use(_ => messageId.timeout(20.seconds))
        }
        message <- client.expect[Json](s"${mailpit.inbox}/api/v1/message/$id")
        text <- IO.fromEither(message.hcursor.get[String]("Text"))
        link <- IO.fromOption(text.linesIterator.find(_.startsWith("http://localhost:5173/reset-password#")))(
          new AssertionError("Missing link")
        )
        html <- IO.fromEither(message.hcursor.get[String]("HTML"))
        _ <- IO.delay {
          html must include("href=\"" + link.replace("&", "&amp;") + "\"")
          html must include("4 hours")
          html must not include "{{"
        }
        params = org.http4s.Query.unsafeFromString(link.split("#").last).params
        token = params("token")
        reset = Request[IO](Method.PUT, uri"/users/id" / params("userId") / "reset-password")
          .withEntity(Json.obj("token" -> Json.fromString(token), "password" -> Json.fromString("changed-password")))
        success <- app.run(reset)
        reuse <- app.run(reset)
        _ <- IO.delay {
          message.hcursor.downField("To").downArray.get[String]("Address").toOption mustBe Some("me@ruchij.com")
          success.status mustBe Status.Ok
          reuse.status mustBe Status.NotFound
        }

        login <- app.run(
          Request[IO](Method.POST, uri"/authentication/login").withEntity(
            Json.obj("email" -> Json.fromString("me@ruchij.com"), "password" -> Json.fromString("changed-password"))
          )
        )
      } yield login.status mustBe Status.Created
    }
  }
}
