package com.ruchij.core.daos.doobie

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

class DatabaseDriverSpec extends AnyFlatSpec with Matchers {

  "parseFromConnectionUrl" should "parse PostgreSQL connection URL" in {
    val result = DatabaseDriver.parseFromConnectionUrl("jdbc:postgresql://localhost:5432/testdb")

    result mustBe Right(DatabaseDriver.PostgreSQL)
  }

  it should "parse PostgreSQL URL with various hosts" in {
    val urls = List(
      "jdbc:postgresql://localhost:5432/mydb",
      "jdbc:postgresql://192.168.1.100:5432/mydb",
      "jdbc:postgresql://db.example.com:5432/mydb",
      "jdbc:postgresql://db.example.com/mydb?ssl=true"
    )

    urls.foreach { url =>
      DatabaseDriver.parseFromConnectionUrl(url) mustBe Right(DatabaseDriver.PostgreSQL)
    }
  }

  // H2 was supported until it was removed, so a leftover H2 URL must fail at startup instead of being accepted
  it should "return Left for an H2 connection URL" in {
    DatabaseDriver.parseFromConnectionUrl("jdbc:h2:mem:test;MODE=PostgreSQL").isLeft mustBe true
  }

  it should "return Left for unsupported connection URLs" in {
    val result = DatabaseDriver.parseFromConnectionUrl("jdbc:mysql://localhost:3306/testdb")

    result.isLeft mustBe true
    result.left.toOption.get.getMessage must include("Unable to infer database driver")
    result.left.toOption.get.getMessage must include("mysql")
  }

  it should "return Left for invalid connection URLs" in {
    val result = DatabaseDriver.parseFromConnectionUrl("not-a-valid-url")

    result.isLeft mustBe true
    result.left.toOption.get mustBe an[IllegalArgumentException]
  }

  it should "return Left for empty connection URL" in {
    val result = DatabaseDriver.parseFromConnectionUrl("")

    result.isLeft mustBe true
  }

  it should "match the lower-case driver name in the URL" in {
    DatabaseDriver.parseFromConnectionUrl("jdbc:postgresql://localhost/test") mustBe Right(DatabaseDriver.PostgreSQL)
  }

  "DatabaseDriver.values" should "contain only PostgreSQL" in {
    DatabaseDriver.values.toList mustBe List(DatabaseDriver.PostgreSQL)
  }

  "DatabaseDriver.PostgreSQL" should "have correct driver class name" in {
    DatabaseDriver.PostgreSQL.driver mustBe "org.postgresql.Driver"
  }

  "DatabaseDriver" should "be an Enum" in {
    DatabaseDriver.withName("PostgreSQL") mustBe DatabaseDriver.PostgreSQL
    an[NoSuchElementException] should be thrownBy DatabaseDriver.withName("H2")
  }

  it should "throw for invalid enum names" in {
    an[NoSuchElementException] should be thrownBy DatabaseDriver.withName("MySQL")
  }

  "entryName" should "return the correct names" in {
    DatabaseDriver.PostgreSQL.entryName mustBe "PostgreSQL"
  }
}
