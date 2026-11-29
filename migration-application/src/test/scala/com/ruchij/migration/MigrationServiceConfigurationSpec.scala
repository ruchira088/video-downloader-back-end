package com.ruchij.migration

import com.ruchij.migration.config.MigrationServiceConfiguration
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers
import pureconfig.ConfigSource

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
}
