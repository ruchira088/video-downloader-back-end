package com.ruchij.migration

import com.ruchij.migration.config.MigrationServiceConfiguration
import com.typesafe.config.{ConfigFactory, ConfigResolveOptions}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers
import pureconfig.ConfigSource

import scala.jdk.CollectionConverters.*
import scala.util.Try

class MigrationServiceConfigurationSpec extends AnyFlatSpec with Matchers {

  "MigrationServiceConfiguration.load" should "successfully load valid configuration" in {
    val configString =
      """
        |database-configuration {
        |  url = "jdbc:postgresql://localhost:5432/test"
        |  user = "testuser"
        |  password = "testpass"
        |}
        |admin-configuration {
        |  hashed-admin-password = "hashedpassword123"
        |}
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val result = MigrationServiceConfiguration.load(ConfigSource.fromConfig(config))

    result.isRight mustBe true
    result.toOption.get.databaseConfiguration.url mustBe "jdbc:postgresql://localhost:5432/test"
    result.toOption.get.databaseConfiguration.user mustBe "testuser"
    result.toOption.get.databaseConfiguration.password mustBe "testpass"
    result.toOption.get.adminConfiguration.hashedAdminPassword mustBe "hashedpassword123"
  }

  it should "return error for missing database configuration" in {
    val configString =
      """
        |admin-configuration {
        |  hashed-admin-password = "hashedpassword123"
        |}
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val result = MigrationServiceConfiguration.load(ConfigSource.fromConfig(config))

    result.isLeft mustBe true
  }

  it should "return error for missing admin configuration" in {
    val configString =
      """
        |database-configuration {
        |  url = "jdbc:postgresql://localhost:5432/test"
        |  user = "testuser"
        |  password = "testpass"
        |}
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val result = MigrationServiceConfiguration.load(ConfigSource.fromConfig(config))

    result.isLeft mustBe true
  }

  it should "return error for empty configuration" in {
    val config = ConfigFactory.empty()
    val result = MigrationServiceConfiguration.load(ConfigSource.fromConfig(config))

    result.isLeft mustBe true
  }

  it should "return error for invalid configuration format" in {
    val configString =
      """
        |database-configuration = "invalid"
        |""".stripMargin

    val config = ConfigFactory.parseString(configString)
    val result = MigrationServiceConfiguration.load(ConfigSource.fromConfig(config))

    result.isLeft mustBe true
  }

  // The application.conf that ships, resolved with `variables` as the only environment variables, so that a variable
  // set on the machine running the tests cannot hide a setting the shipped configuration fails to provide
  private def packagedConfiguration(variables: Map[String, String]) =
    Try {
      ConfigFactory
        .parseResources("application.conf")
        .withFallback(ConfigFactory.parseMap(variables.asJava))
        .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))
    }.map(config => MigrationServiceConfiguration.load(ConfigSource.fromConfig(config)))

  "The packaged application.conf" should "read the database URL from DATABASE_URL" in {
    val databaseUrl = "jdbc:postgresql://postgres:5432/video-downloader"

    packagedConfiguration(Map("DATABASE_URL" -> databaseUrl)).get.map(_.databaseConfiguration.url) mustBe
      Right(databaseUrl)
  }

  it should "fail without DATABASE_URL, since there is no default database" in {
    packagedConfiguration(Map.empty).get.isLeft mustBe true
  }
}
