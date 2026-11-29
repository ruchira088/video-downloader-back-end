package com.ruchij.core.test

import com.typesafe.config.{ConfigFactory, ConfigResolveOptions}
import pureconfig.error.{ConfigReaderFailures, ThrowableFailure}
import pureconfig.ConfigObjectSource

import scala.jdk.CollectionConverters.*
import scala.util.Try

object PackagedConfiguration {

  /** The application.conf files on the test's classpath, read as the packaged application reads them, with `variables`
    * as the only environment variables. The machine's own environment is ignored, so a variable set on a developer's
    * machine or in CI cannot hide a setting that the shipped configuration fails to provide.
    */
  def apply(variables: Map[String, String]): ConfigObjectSource =
    ConfigObjectSource {
      Try {
        ConfigFactory
          .parseResources("application.conf")
          .withFallback(ConfigFactory.parseMap(variables.asJava))
          .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))
      }.toEither.left.map(throwable => ConfigReaderFailures(ThrowableFailure(throwable, None)))
    }
}
