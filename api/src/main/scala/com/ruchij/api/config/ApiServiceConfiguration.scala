package com.ruchij.api.config

import cats.ApplicativeThrow
import com.comcast.ip4s.{host, port}
import com.ruchij.core.config.*
import com.ruchij.core.types.FunctionKTypes.{given, *}
import com.ruchij.migration.config.DatabaseConfiguration
import pureconfig.ConfigObjectSource
import pureconfig.ConfigReader
import pureconfig.error.ConfigReaderException

final case class ApiServiceConfiguration(
  httpConfiguration: HttpConfiguration,
  storageConfiguration: StorageConfiguration,
  databaseConfiguration: DatabaseConfiguration,
  redisConfiguration: RedisConfiguration,
  authenticationConfiguration: AuthenticationConfiguration,
  pubsubConfiguration: PubsubConfiguration,
  spaSiteRendererConfiguration: SpaSiteRendererConfiguration,
  sentryConfiguration: SentryConfiguration,
  httpProxyConfiguration: Option[HttpProxyConfiguration],
  fallbackSyncConfiguration: FallbackSyncConfiguration = FallbackSyncConfiguration.Disabled,
  metricsConfiguration: MetricsConfiguration = MetricsConfiguration(host"0.0.0.0", port"9002")
) derives ConfigReader

object ApiServiceConfiguration {
  def parse[F[_]: ApplicativeThrow](configObjectSource: ConfigObjectSource): F[ApiServiceConfiguration] =
    configObjectSource
      .load[ApiServiceConfiguration]
      .left
      .map(failure => ConfigReaderException.apply[ApiServiceConfiguration](failure))
      .toType[F, Throwable]
}
