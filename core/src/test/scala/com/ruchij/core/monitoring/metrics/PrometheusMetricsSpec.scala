package com.ruchij.core.monitoring.metrics

import cats.effect.IO
import com.ruchij.core.test.IOSupport.runIO
import org.http4s.implicits.*
import org.http4s.{Request, Status}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import scala.concurrent.duration.*

class PrometheusMetricsSpec extends AnyFlatSpec with Matchers {
  private val timer = TimerMetric("test.operation", "A test operation", Seq(100.millis, 1.second))

  "GET /metrics" should "serve the recorded, JVM and process metrics in the Prometheus format" in runIO {
    PrometheusMetrics.create[IO]("test-app").use { prometheusMetrics =>
      for {
        _ <- prometheusMetrics.metrics.record(timer, 500.millis, "kind" -> "a")
        response <- MetricsServer.routes[IO](prometheusMetrics).run(Request[IO](uri = uri"/metrics"))
        body <- response.as[String]
      } yield {
        response.status mustBe Status.Ok
        response.headers.headers.map(_.value) must contain("text/plain; version=0.0.4; charset=utf-8")

        val lines = body.linesIterator.toList
        def bucket(le: String) =
          lines.find(line => line.startsWith("test_operation_seconds_bucket{") && line.contains(s"""le="$le""""))

        bucket("0.1").value must endWith(" 0")
        bucket("1.0").value must endWith(" 1")
        bucket("1.0").value must (include("""application="test-app"""") and include("""kind="a""""))

        body must (include("jvm_memory_used_bytes") and include("process_cpu_usage") and include("jvm_gc_"))
      }
    }
  }

  it should "not serve any other path" in runIO {
    PrometheusMetrics.create[IO]("test-app").use { prometheusMetrics =>
      MetricsServer.routes[IO](prometheusMetrics).run(Request[IO](uri = uri"/")).map(_.status mustBe Status.NotFound)
    }
  }

  extension (maybeLine: Option[String]) private def value: String = maybeLine.getOrElse(fail("No such bucket"))
}
