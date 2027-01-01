import sbt.*

object Dependencies {
  val ScalaVersion = "3.10.1"
  private val Http4sVersion = "0.23.39"
  private val CirceVersion = "0.14.17"
  private val FlywayVersion = "13.15.0"

  lazy val http4sDsl = "org.http4s" %% "http4s-dsl" % Http4sVersion

  lazy val http4sEmberServer = "org.http4s" %% "http4s-ember-server" % Http4sVersion

  lazy val http4sCirce = "org.http4s" %% "http4s-circe" % Http4sVersion

  lazy val http4sJdkHttpClient = "org.http4s" %% "http4s-jdk-http-client" % "0.10.0"

  private val CatsEffectVersion = "3.7.1"

  lazy val catsEffect = "org.typelevel" %% "cats-effect" % CatsEffectVersion

  lazy val catsEffectTestkit = "org.typelevel" %% "cats-effect-testkit" % CatsEffectVersion

  lazy val fs2Kafka = "org.typelevel" %% "fs2-kafka" % "4.3.0"

  lazy val fs2KafkaVulkan = "org.typelevel" %% "fs2-kafka-vulcan" % "4.2.0"

  lazy val kafkaAvroSerializer = "io.confluent" % "kafka-avro-serializer" % "8.4.1"

  lazy val vulkanGeneric = "com.github.fd4s" %% "vulcan-generic" % "1.14.1"

  lazy val circeGeneric = "io.circe" %% "circe-generic" % CirceVersion

  lazy val circeParser = "io.circe" %% "circe-parser" % CirceVersion

  lazy val circeLiteral = "io.circe" %% "circe-literal" % CirceVersion

  lazy val doobie = "org.tpolecat" %% "doobie-core" % "1.0.0-RC12"

  lazy val doobieHikari = "org.tpolecat" %% "doobie-hikari" % "1.0.0-RC12"

  lazy val jsoup = "org.jsoup" % "jsoup" % "1.24.1"

  private val PureconfigVersion = "0.17.12"

  lazy val pureconfig = "com.github.pureconfig" %% "pureconfig-core" % PureconfigVersion

  lazy val flywayCore = "org.flywaydb" % "flyway-core" % FlywayVersion

  lazy val flywayPostgresql = "org.flywaydb" % "flyway-database-postgresql" % FlywayVersion

  lazy val postgresql = "org.postgresql" % "postgresql" % "42.7.15"

  lazy val apacheTika = "org.apache.tika" % "tika-core" % "4.3.0"

  lazy val redis4CatsEffects = "dev.profunktor" %% "redis4cats-effects" % "2.0.6"

  lazy val redis4catsStreams = "dev.profunktor" %% "redis4cats-streams" % "2.0.6"

  lazy val jbcrypt = "org.mindrot" % "jbcrypt" % "0.4"

  lazy val webauthnServer = "com.yubico" % "webauthn-server-core" % "2.10.1"

  private val TestContainersVersion = "2.0.5"

  lazy val testContainers = "org.testcontainers" % "testcontainers" % TestContainersVersion

  lazy val kafkaTestContainer = "org.testcontainers" % "testcontainers-kafka" % TestContainersVersion

  lazy val postgresqlTestContainer = "org.testcontainers" % "testcontainers-postgresql" % TestContainersVersion

  lazy val redisTestContainer = "com.redis" % "testcontainers-redis" % "3.0.1"

  lazy val logbackClassic = "ch.qos.logback" % "logback-classic" % "1.6.10"

  lazy val logstashLogbackEncoder = "net.logstash.logback" % "logstash-logback-encoder" % "9.0"

  lazy val scalaLogging = "com.typesafe.scala-logging" %% "scala-logging" % "4.0.0"

  lazy val scalaTest = "org.scalatest" %% "scalatest" % "3.2.20"

  lazy val scalaMock = "org.scalamock" %% "scalamock-scalatest" % "7.6.3"

  lazy val pegdown = "org.pegdown" % "pegdown" % "1.6.0"

  lazy val sentry = "io.sentry" % "sentry" % "8.69.0"

  lazy val micrometerPrometheus = "io.micrometer" % "micrometer-registry-prometheus" % "1.18.1"

  lazy val perceptualHash = "dev.brachtendorf" % "JImageHash" % "1.0.0"

  lazy val jakartaMail = "org.eclipse.angus" % "jakarta.mail" % "2.0.5"

  private val AwsSdkVersion = "2.61.4"

  // SES, SQS and DynamoDB use async Netty. Web identity uses synchronous STS, so keep its default HTTP client.
  private val awsApache5Client = ExclusionRule("software.amazon.awssdk", "apache5-client")

  lazy val awsSts = "software.amazon.awssdk" % "sts" % AwsSdkVersion

  lazy val awsSesV2 = ("software.amazon.awssdk" % "sesv2" % AwsSdkVersion).excludeAll(awsApache5Client)

  lazy val awsSqs = ("software.amazon.awssdk" % "sqs" % AwsSdkVersion).excludeAll(awsApache5Client)

  lazy val awsDynamoDb = ("software.amazon.awssdk" % "dynamodb" % AwsSdkVersion).excludeAll(awsApache5Client)

  // The AWS SDK's netty-nio-client and lettuce (under redis4cats) each pull in Netty at a different 4.1.x version,
  // and eviction alone would leave the DNS resolver modules that only lettuce uses on the older one. Pinning every
  // Netty module keeps them on a single version.
  // Keep this equal to the `netty.version` property in the aws-sdk-java-pom of AwsSdkVersion (4.1.140.Final for
  // 2.61.4), and check it on every SDK bump: these overrides win over whatever the SDK asks for, so leaving this
  // behind would silently downgrade netty-nio-client's Netty to a version the SDK was never built or tested against.
  private val NettyVersion = "4.1.140.Final"

  lazy val nettyOverrides: Seq[ModuleID] =
    Seq(
      "netty-buffer",
      "netty-codec",
      "netty-codec-dns",
      "netty-codec-http",
      "netty-codec-http2",
      "netty-common",
      "netty-handler",
      "netty-resolver",
      "netty-resolver-dns",
      "netty-transport",
      "netty-transport-classes-epoll",
      "netty-transport-native-unix-common"
    ).map(module => "io.netty" % module % NettyVersion)

  // webauthn-server-core asks for ranges of versions, which would resolve to whatever is newest on the day of the build,
  // even an alpha release. Keep the Jackson modules on the version of jackson-databind that the other dependencies ask
  // for, and check it when they are bumped, since these overrides win.
  private val JacksonVersion = "2.22.4"

  lazy val webauthnOverrides: Seq[ModuleID] =
    Seq(
      "com.fasterxml.jackson.core" % "jackson-annotations" % "2.22",
      "com.fasterxml.jackson.core" % "jackson-core" % JacksonVersion,
      "com.fasterxml.jackson.core" % "jackson-databind" % JacksonVersion,
      "com.fasterxml.jackson.dataformat" % "jackson-dataformat-cbor" % JacksonVersion,
      "com.fasterxml.jackson.datatype" % "jackson-datatype-jsr310" % JacksonVersion,
      "com.upokecenter" % "cbor" % "4.5.6"
    )

  lazy val logging: Seq[ModuleID] = Seq(scalaLogging, logbackClassic, logstashLogbackEncoder)

  lazy val circe: Seq[ModuleID] = Seq(circeGeneric, circeParser)
}
