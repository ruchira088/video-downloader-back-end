package com.ruchij.core.monitoring.metrics

import cats.effect.IO
import cats.effect.testkit.TestControl
import com.ruchij.core.monitoring.metrics.Metrics.*
import com.ruchij.core.test.IOSupport.{error, runIO}
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.*

class MicrometerMetricsSpec extends AnyFlatSpec with Matchers {
  private val timer = TimerMetric("test.operation", "A test operation", TimerMetric.LatencyBuckets)

  private def seconds(meterRegistry: MeterRegistry, outcome: String): Double =
    meterRegistry.get("test.operation").tags("kind", "a", "outcome", outcome).timer().totalTime(TimeUnit.SECONDS)

  "time" should "record how long a successful effect took" in runIO {
    val registry = new SimpleMeterRegistry()
    val metrics = new MicrometerMetrics[IO](registry)

    TestControl.executeEmbed(metrics.time(timer, "kind" -> "a")(IO.sleep(2.seconds).as("result"))).map { result =>
      result mustBe "result"
      seconds(registry, "success") mustBe 2
    }
  }

  it should "record a failed effect and raise its error" in runIO {
    val registry = new SimpleMeterRegistry()
    val metrics = new MicrometerMetrics[IO](registry)
    val exception = new RuntimeException("failure")

    TestControl
      .executeEmbed {
        metrics.time(timer, "kind" -> "a")(IO.sleep(3.seconds).productR(IO.raiseError[Unit](exception))).error
      }
      .map { throwable =>
        throwable mustBe exception
        seconds(registry, "error") mustBe 3
      }
  }

  it should "record a canceled effect" in runIO {
    val registry = new SimpleMeterRegistry()
    val metrics = new MicrometerMetrics[IO](registry)

    TestControl.executeEmbed(metrics.time(timer, "kind" -> "a")(IO.never[Unit]).timeoutTo(4.seconds, IO.unit)).map {
      _ => seconds(registry, "canceled") mustBe 4
    }
  }

  "timeStream" should "record the time until the stream ends" in runIO {
    val registry = new SimpleMeterRegistry()
    val metrics = new MicrometerMetrics[IO](registry)

    TestControl
      .executeEmbed {
        metrics.timeStream(timer, "kind" -> "a")(fs2.Stream.sleep[IO](5.seconds).as("line")).compile.toList
      }
      .map { lines =>
        lines mustBe List("line")
        seconds(registry, "success") mustBe 5
      }
  }

  "record" should "not fail the caller when the metric cannot be recorded" in runIO {
    val registry = new SimpleMeterRegistry()
    // The name is already taken by a different type of meter, which Micrometer rejects
    registry.counter("test.operation", "kind", "a")

    new MicrometerMetrics[IO](registry).record(timer, 1.second, "kind" -> "a").map(_ mustBe ())
  }

  "increment" should "add to the counter" in runIO {
    val registry = new SimpleMeterRegistry()
    val metrics = new MicrometerMetrics[IO](registry)

    metrics.increment("test.bytes", 5, "kind" -> "a").productR(metrics.increment("test.bytes", 7, "kind" -> "a")).map {
      _ => registry.get("test.bytes").tags("kind", "a").counter().count() mustBe 12
    }
  }

  "active" should "count the resources in use" in runIO {
    val registry = new SimpleMeterRegistry()
    val metrics = new MicrometerMetrics[IO](registry)
    val current = IO.delay(registry.get("test.active").tags("kind", "a").gauge().value())
    val resource = metrics.active("test.active", "kind" -> "a")

    for {
      both <- resource.surround(resource.surround(current))
      none <- current
    } yield {
      both mustBe 2
      none mustBe 0
    }
  }

  it should "keep its value once the metrics are garbage collected" in runIO {
    val registry = new SimpleMeterRegistry()

    // Collected as soon as it is cleared, which shows that the garbage collection has run
    def useMetrics: IO[WeakReference[Metrics[IO]]] =
      IO.defer {
        val metrics = new MicrometerMetrics[IO](registry)
        metrics.active("test.active", "kind" -> "a").use_.as(new WeakReference[Metrics[IO]](metrics))
      }

    for {
      reference <- useMetrics
      _ <- IO.blocking(System.gc()).andWait(10.millis).untilM_(IO.delay(reference.get() == null)).timeout(30.seconds)
      value <- IO.delay(registry.get("test.active").tags("kind", "a").gauge().value())
    } yield value mustBe 0
  }
}
