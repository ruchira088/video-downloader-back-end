package com.ruchij.api

import cats.effect.{IO, Resource}
import com.comcast.ip4s.{ipv4, port}
import com.ruchij.api.config.{
  ApiServiceConfiguration,
  AuthenticationConfiguration,
  FallbackSyncConfiguration,
  HttpConfiguration
}
import com.ruchij.api.test.matchers.*
import com.ruchij.api.test.utils.JsonUtils
import com.ruchij.core.config.*
import com.ruchij.core.external.CoreResourcesProvider
import com.ruchij.core.external.containers.{PostgresContainer, RedisContainer}
import com.ruchij.core.messaging.PubSub.PubsubType
import com.ruchij.core.monitoring.metrics.{Metrics, PrometheusMetrics}
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.migration.MigrationApp
import fs2.io.file.Files
import io.circe.literal.*
import org.http4s.circe.CirceEntityEncoder.*
import org.http4s.headers.Authorization
import org.http4s.implicits.*
import org.http4s.{AuthScheme, Credentials, HttpApp, Method, Request, Status}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*

/** Boots the whole API against an in-memory database and a Redis container, then drives a few requests through the real
  * routes, services and DAOs. It guards the hand-written wiring in ApiApp.program.
  */
class ApiAppSpec extends AnyFlatSpec with Matchers {

  private def httpApp(metrics: Metrics[IO]): Resource[IO, HttpApp[IO]] =
    for {
      redisConfiguration <- RedisContainer.create[IO]
      databaseConfiguration <- PostgresContainer.create[IO]
      _ <- Resource.eval {
        MigrationApp.migration[IO](CoreResourcesProvider.migrationServiceConfiguration(databaseConfiguration))
      }
      storageFolder <- Files[IO].tempDirectory

      apiServiceConfiguration = ApiServiceConfiguration(
        HttpConfiguration(ipv4"127.0.0.1", port"8000", None),
        StorageConfiguration(
          storageFolder.resolve("videos").toString,
          storageFolder.resolve("images").toString,
          List.empty
        ),
        databaseConfiguration,
        redisConfiguration,
        AuthenticationConfiguration(1.day),
        PubsubConfiguration(PubsubType.Doobie, None, None, Some(databaseConfiguration)),
        SpaSiteRendererConfiguration(uri"http://localhost:1"),
        SentryConfiguration(None, "test", 1.0),
        None,
        FallbackSyncConfiguration.Disabled
      )

      httpApp <- ApiApp.create[IO](apiServiceConfiguration, metrics)
    } yield httpApp

  private def bearer(secret: String) = Authorization(Credentials.Token(AuthScheme.Bearer, secret))

  private def login(httpApp: HttpApp[IO], email: String, password: String): IO[String] =
    httpApp
      .run(
        Request[IO](method = Method.POST, uri = uri"/authentication/login")
          .withEntity(json"""{"email": $email, "password": $password}""")
      )
      .flatMap { response =>
        IO.delay(response must haveStatus(Status.Created)).productR(JsonUtils.fromResponse(response))
      }
      .flatMap(json => IO.fromEither(json.hcursor.get[String]("secret")))

  "ApiApp.create" should "wire the application so users can register, authenticate and read worker status" in runIO {
    httpApp(Metrics.noOp[IO]).use { app =>
      for {
        createResponse <- app.run(
          Request[IO](method = Method.POST, uri = uri"/users").withEntity(
            json"""{"firstName": "Smoke", "lastName": "Test", "email": "smoke.test@example.com", "password": "smoke-password"}"""
          )
        )
        _ <- IO.delay {
          createResponse must haveStatus(Status.Created)
          createResponse must beJsonContentType
        }

        userSecret <- login(app, "smoke.test@example.com", "smoke-password")

        userResponse <- app.run(
          Request[IO](method = Method.GET, uri = uri"/authentication/user").putHeaders(bearer(userSecret))
        )
        userJson <- JsonUtils.fromResponse(userResponse)
        _ <- IO.delay {
          userResponse must haveStatus(Status.Ok)
          userJson.hcursor.get[String]("email").toOption mustBe Some("smoke.test@example.com")
          userJson.hcursor.get[String]("role").toOption mustBe Some("User")
        }

        initialWorkerStatus <- app.run(
          Request[IO](method = Method.GET, uri = uri"/schedule/worker-status").putHeaders(bearer(userSecret))
        )
        _ <- IO.delay {
          initialWorkerStatus must haveStatus(Status.Ok)
          initialWorkerStatus must haveJson(json"""{"workerStatus": "Available"}""")
        }

        // The migration seeds the admin user; the default password is "top-secret"
        adminSecret <- login(app, "me@ruchij.com", "top-secret")

        pauseResponse <- app.run(
          Request[IO](method = Method.PUT, uri = uri"/schedule/worker-status")
            .putHeaders(bearer(adminSecret))
            .withEntity(json"""{"workerStatus": "Paused"}""")
        )
        pausedWorkerStatus <- app.run(
          Request[IO](method = Method.GET, uri = uri"/schedule/worker-status").putHeaders(bearer(userSecret))
        )
        _ <- IO.delay {
          pauseResponse must haveStatus(Status.Ok)
          pausedWorkerStatus must haveJson(json"""{"workerStatus": "Paused"}""")
        }

        unauthenticatedResponse <- app.run(Request[IO](method = Method.GET, uri = uri"/videos/search"))
        _ <- IO.delay(unauthenticatedResponse must haveStatus(Status.Unauthorized))
      } yield ()
    }
  }

  it should "report metrics for the requests, and for the authentication, database and Redis calls behind them" in runIO {
    PrometheusMetrics
      .create[IO]("api")
      .flatMap(prometheusMetrics => httpApp(prometheusMetrics.metrics).map(prometheusMetrics -> _))
      .use { case (prometheusMetrics, app) =>
        for {
          adminSecret <- login(app, "me@ruchij.com", "top-secret")
          response <- app.run(
            Request[IO](method = Method.GET, uri = uri"/schedule/id/missing").putHeaders(bearer(adminSecret))
          )
          _ <- response.body.compile.drain
          workerStatusResponse <- app.run(
            Request[IO](method = Method.PUT, uri = uri"/schedule/worker-status")
              .putHeaders(bearer(adminSecret))
              .withEntity(json"""{"workerStatus": "Available"}""")
          )
          _ <- workerStatusResponse.body.compile.drain
          samples <- prometheusMetrics.scrape.map(_.linesIterator.toList)
        } yield {
          def count(metric: String, labels: (String, String)*): Option[Double] =
            samples
              .find { sample =>
                sample.startsWith(s"$metric{") &&
                labels.forall { case (name, value) => sample.contains(s"""$name="$value"""") }
              }
              .map(_.split(' ').last.toDouble)

          response must haveStatus(Status.NotFound)
          workerStatusResponse must haveStatus(Status.Ok)

          count(
            "http_server_requests_seconds_count",
            "route" -> "/schedule/id/{videoId}",
            "method" -> "GET",
            "status" -> "404"
          ) mustBe Some(1)
          count("auth_seconds_count", "operation" -> "login", "outcome" -> "success") mustBe Some(1)
          count("auth_seconds_count", "operation" -> "authenticate", "outcome" -> "success") mustBe Some(2)

          // One transaction to log in and one to authenticate each of the two requests after it
          count("db_transaction_seconds_count", "component" -> "authentication") mustBe Some(3)
          count("db_transaction_seconds_count", "component" -> "scheduling") mustBe defined

          count("kv_operation_seconds_count", "key_space" -> "authentication", "operation" -> "get") mustBe Some(2)

          // Only the worker status change publishes a message, so no other response waits for the message broker
          samples.count(_.startsWith("messaging_publish_seconds_count{")) mustBe 1
          count("messaging_publish_seconds_count", "topic" -> "worker-status-updates") mustBe Some(1)

          count("hikaricp_connections_max") mustBe defined

          // Prometheus sets these on everything it scrapes from a pod, replacing any label of the same name
          val targetLabels = "[{,](job|instance|namespace|pod|container|endpoint)=".r
          samples.filter(sample => targetLabels.findFirstIn(sample).isDefined) mustBe empty
        }
      }
  }
}
