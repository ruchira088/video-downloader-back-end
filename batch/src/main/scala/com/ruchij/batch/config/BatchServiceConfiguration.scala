package com.ruchij.batch.config

import cats.ApplicativeThrow
import com.comcast.ip4s.{host, port}
import com.ruchij.core.config.{
  HttpProxyConfiguration,
  MetricsConfiguration,
  PubsubConfiguration,
  RedisConfiguration,
  SentryConfiguration,
  SpaSiteRendererConfiguration,
  StorageConfiguration
}
import com.ruchij.core.types.FunctionKTypes.{given, *}
import com.ruchij.migration.config.DatabaseConfiguration
import pureconfig.ConfigObjectSource
import pureconfig.ConfigReader
import pureconfig.error.ConfigReaderException

final case class BatchServiceConfiguration(
  storageConfiguration: StorageConfiguration,
  workerConfiguration: WorkerConfiguration,
  databaseConfiguration: DatabaseConfiguration,
  pubsubConfiguration: PubsubConfiguration,
  redisConfiguration: RedisConfiguration,
  spaSiteRendererConfiguration: SpaSiteRendererConfiguration,
  sentryConfiguration: SentryConfiguration,
  httpProxyConfiguration: Option[HttpProxyConfiguration],
  retryConfiguration: RetryConfiguration = RetryConfiguration.Default,
  healthConfiguration: HealthConfiguration = HealthConfiguration(),
  metricsConfiguration: MetricsConfiguration = MetricsConfiguration(host"0.0.0.0", port"9003"),
  emailConfiguration: EmailConfiguration = EmailConfiguration()
) derives ConfigReader

object BatchServiceConfiguration {
  def parse[F[_]: ApplicativeThrow](configObjectSource: ConfigObjectSource): F[BatchServiceConfiguration] =
    configObjectSource
      .load[BatchServiceConfiguration]
      .left
      .map(ConfigReaderException.apply[BatchServiceConfiguration])
      .toType[F, Throwable]

}
