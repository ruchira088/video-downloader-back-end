package com.ruchij.core.monitoring.metrics

import scala.concurrent.duration.*
import scala.language.postfixOps

/** A histogram of durations. Every bucket is a time series for each combination of tag values, so the buckets are kept
  * few, and tag values must always come from a small, fixed set. Never use IDs, URLs or anything else a client chooses.
  */
final case class TimerMetric(name: String, description: String, buckets: Seq[FiniteDuration])

object TimerMetric {

  /** For operations that a request waits on */
  val LatencyBuckets: Seq[FiniteDuration] =
    Seq(
      1 millisecond,
      5 milliseconds,
      10 milliseconds,
      25 milliseconds,
      50 milliseconds,
      100 milliseconds,
      250 milliseconds,
      500 milliseconds,
      1 second,
      2500 milliseconds,
      5 seconds,
      10 seconds,
      30 seconds
    )

  /** For background work, such as downloading a video */
  val JobBuckets: Seq[FiniteDuration] =
    Seq(
      500 milliseconds,
      1 second,
      5 seconds,
      15 seconds,
      30 seconds,
      1 minute,
      5 minutes,
      15 minutes,
      30 minutes,
      1 hour,
      3 hours
    )

  val DatabaseTransaction: TimerMetric =
    TimerMetric("db.transaction", "Database transactions, including the wait for a connection", LatencyBuckets)

  val KeyValueStoreOperation: TimerMetric =
    TimerMetric("kv.operation", "Key-value store (Redis) operations", LatencyBuckets)

  val HttpClientRequest: TimerMetric =
    TimerMetric("http.client.requests", "Outgoing HTTP requests, until the response headers arrive", LatencyBuckets)

  val MessagePublish: TimerMetric =
    TimerMetric("messaging.publish", "Publishing a single message", LatencyBuckets)

  val CliCommand: TimerMetric =
    TimerMetric("cli.command", "External programs, such as yt-dlp and ffmpeg", JobBuckets)
}
