package com.ruchij.api.web.middleware

import cats.data.Kleisli
import cats.effect.IO
import cats.effect.testkit.TestControl
import com.ruchij.core.monitoring.metrics.MicrometerMetrics
import com.ruchij.core.test.IOSupport.{error, runIO}
import fs2.Stream
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.http4s.headers.`Content-Type`
import org.http4s.implicits.*
import org.http4s.{HttpApp, MediaType, Method, Request, Response, Status}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*

class HttpServerMetricsSpec extends AnyFlatSpec with Matchers {
  private val videoRequest = Request[IO](uri = uri"/assets/video/id/my-video")

  private class Fixture(handler: Request[IO] => IO[Response[IO]]) {
    val registry = new SimpleMeterRegistry()
    val httpApp: HttpApp[IO] = HttpServerMetrics(new MicrometerMetrics[IO](registry))(Kleisli(handler))

    def seconds(name: String, tags: String*): Double =
      registry.get(name).tags(tags*).timer().totalTime(TimeUnit.SECONDS)
  }

  "HttpServerMetrics" should "time requests by method, endpoint and status" in runIO {
    val fixture = new Fixture(_ => IO.sleep(2.seconds).as(Response[IO](Status.NotFound)))
    import fixture.*

    TestControl.executeEmbed(httpApp.run(Request[IO](uri = uri"/videos/id/my-video"))).map { response =>
      response.status mustBe Status.NotFound
      seconds("http.server.requests", "method", "GET", "route", "/videos/id/{videoId}", "status", "404") mustBe 2
    }
  }

  it should "time the body separately from the request and count its bytes" in runIO {
    val body = Stream.emits(List.fill(10)(1: Byte)) ++ Stream.sleep_[IO](3.seconds)
    val fixture = new Fixture(_ => IO.sleep(1.second).as(Response[IO](body = body)))
    import fixture.*

    TestControl.executeEmbed(httpApp.run(videoRequest).flatMap(_.body.compile.count)).map { size =>
      size mustBe 10
      seconds("http.server.requests", "route", "/assets/video/id/{id}", "status", "200") mustBe 1
      seconds("http.server.response.body", "route", "/assets/video/id/{id}", "outcome", "success") mustBe 3
      registry.get("http.server.response.bytes").tags("route", "/assets/video/id/{id}").counter().count() mustBe 10
    }
  }

  it should "count open event streams rather than time them" in runIO {
    val fixture = new Fixture(_ =>
      IO.pure(Response[IO](body = Stream.never[IO]).putHeaders(`Content-Type`(MediaType.`text/event-stream`)))
    )
    import fixture.*
    val openStreams =
      IO.delay(registry.get("http.server.event.streams").tags("route", "/schedule/updates").gauge().value())

    TestControl
      .executeEmbed {
        for {
          response <- httpApp.run(Request[IO](uri = uri"/schedule/updates"))
          fiber <- response.body.compile.drain.start
          whileOpen <- IO.sleep(1.second).productR(openStreams)
          _ <- fiber.cancel
          afterwards <- openStreams
        } yield (whileOpen, afterwards)
      }
      .map { counts =>
        counts mustBe (1d, 0d)
        Option(registry.find("http.server.response.body").timer()) mustBe None
      }
  }

  it should "record requests that fail or are canceled before there is a response" in runIO {
    val fixture = new Fixture(request =>
      if (request.method == Method.POST) IO.raiseError(new RuntimeException("failure")) else IO.never
    )
    import fixture.*

    TestControl
      .executeEmbed {
        httpApp
          .run(videoRequest.withMethod(Method.POST))
          .error
          .productR(httpApp.run(videoRequest).void.timeoutTo(2.seconds, IO.unit))
      }
      .map { _ =>
        registry.get("http.server.requests").tags("method", "POST", "status", "500").timer().count() mustBe 1
        seconds("http.server.requests", "method", "GET", "status", "canceled") mustBe 2
        registry.get("http.server.requests.active").gauge().value() mustBe 0
      }
  }

  it should "group unusual methods together, so that clients cannot create new ones" in runIO {
    val fixture = new Fixture(_ => IO.pure(Response[IO](Status.NotFound)))
    import fixture.*

    IO.fromEither(Method.fromString("MADEUP")).flatMap(method => httpApp.run(videoRequest.withMethod(method))).map {
      _ =>
        registry.get("http.server.requests").tags("method", "OTHER").timer().count() mustBe 1
    }
  }
}
