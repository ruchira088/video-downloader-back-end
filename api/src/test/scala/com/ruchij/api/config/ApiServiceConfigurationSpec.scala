package com.ruchij.api.config

import cats.effect.IO
import com.comcast.ip4s.{ipv4, port}
import com.ruchij.core.config.{
  HttpProxyConfiguration,
  KafkaConfiguration,
  PubsubConfiguration,
  RedisConfiguration,
  SentryConfiguration,
  SpaSiteRendererConfiguration,
  StorageConfiguration
}
import com.ruchij.core.messaging.PubSub.PubsubType
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.test.PackagedConfiguration
import com.ruchij.migration.config.DatabaseConfiguration
import org.http4s.implicits.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers
import pureconfig.ConfigSource

import scala.concurrent.duration.DurationInt
import scala.language.postfixOps

class ApiServiceConfigurationSpec extends AnyFlatSpec with Matchers {

  "ApiServiceConfiguration.parse" should "parse the ConfigObjectSource" in runIO {
    val configSource =
      s"""
        http-configuration {
          host = "127.0.0.1"

          port = 80

          allowed-origins = "*.localhost;*.ruchij.com"
          allowed-origins = $${?HTTP_ALLOWED_ORIGINS}
        }

        storage-configuration {
          video-folder = "./videos"
          video-folder = $${?VIDEO_FOLDER}

          image-folder = "./images"
          image-folder = $${?IMAGE_FOLDER}

          other-video-folders = "./video-folder-1;./video-folder-2"
          other-video-folders = $${?OTHER_VIDEO_FOLDERS}
        }

        database-configuration {
          url = "jdbc:postgresql://localhost:5432/video-downloader"

          user = ""
          user = $${?DATABASE_USER}

          password = ""
          password = $${?DATABASE_PASSWORD}
        }

        redis-configuration {
          hostname = "localhost"
          hostname = $${?REDIS_HOSTNAME}

          port = 6379
          port = $${?REDIS_PORT}

          password = "redis-password"
          password = $${?REDIS_PASSWORD}
        }

        authentication-configuration {
          session-duration = "30 days"
          session-duration = $${?SESSION_DURATION}
        }

        pubsub-configuration {
          type = "Kafka"

          kafka-configuration {
            prefix = "local"
            prefix = $${?KAFKA_PREFIX}

            bootstrap-servers = "kafka-cluster:9092"

            schema-registry = "http://kafka-cluster:8081"
          }
        }

        spa-site-renderer-configuration {
          uri = "http://spa-renderer-service:8000"
          uri = $${?SPA_SITE_RENDERER}
        }

        sentry-configuration {
          dsn = "https://key@sentry.io/123"
          environment = "test"
          traces-sample-rate = 0.5
        }
      """

    val expectedApiServiceConfiguration =
      ApiServiceConfiguration(
        HttpConfiguration(ipv4"127.0.0.1", port"80", Some(Set("*.localhost", "*.ruchij.com"))),
        StorageConfiguration("./videos", "./images", List("./video-folder-1", "./video-folder-2")),
        DatabaseConfiguration("jdbc:postgresql://localhost:5432/video-downloader", "", ""),
        RedisConfiguration("localhost", 6379, Some("redis-password")),
        AuthenticationConfiguration(30 days),
        PubsubConfiguration(
          PubsubType.Kafka,
          Some(KafkaConfiguration("local", "kafka-cluster:9092", uri"http://kafka-cluster:8081")),
          None,
          None
        ),
        SpaSiteRendererConfiguration(uri"http://spa-renderer-service:8000"),
        SentryConfiguration(Some("https://key@sentry.io/123"), "test", 0.5),
        None,
        FallbackSyncConfiguration.Disabled
      )

    ApiServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { apiServiceConfiguration =>
      IO.delay {
        apiServiceConfiguration mustBe expectedApiServiceConfiguration
      }
    }
  }

  it should "parse with Redis pubsub configuration" in runIO {
    val configSource =
      s"""
        http-configuration {
          host = "127.0.0.1"
          port = 80
          allowed-origins = "*.localhost"
        }

        storage-configuration {
          video-folder = "./videos"
          image-folder = "./images"
          other-video-folders = ""
        }

        database-configuration {
          url = "jdbc:postgresql://localhost:5432/test"
          user = ""
          password = ""
        }

        redis-configuration {
          hostname = "localhost"
          port = 6379
          password = ""
        }

        authentication-configuration {
          session-duration = "30 days"
        }

        pubsub-configuration {
          type = "Redis"

          redis-configuration {
            hostname = "redis-host"
            port = 6380
            password = "secret"
          }
        }

        spa-site-renderer-configuration {
          uri = "http://spa-renderer:8000"
        }

        sentry-configuration {
          environment = "test"
          traces-sample-rate = 1.0
        }
      """

    ApiServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
      IO.delay {
        config.pubsubConfiguration.pubsubType mustBe PubsubType.Redis
        config.pubsubConfiguration.redisConfiguration must not be empty
        config.pubsubConfiguration.kafkaConfiguration mustBe None
        config.pubsubConfiguration.databaseConfiguration mustBe None

        val redisConfig = config.pubsubConfiguration.redisConfiguration.get
        redisConfig.hostname mustBe "redis-host"
        redisConfig.port mustBe 6380
        redisConfig.password mustBe Some("secret")
      }
    }
  }

  it should "parse with Doobie pubsub configuration" in runIO {
    val configSource =
      s"""
        http-configuration {
          host = "127.0.0.1"
          port = 80
          allowed-origins = "*.localhost"
        }

        storage-configuration {
          video-folder = "./videos"
          image-folder = "./images"
          other-video-folders = ""
        }

        database-configuration {
          url = "jdbc:postgresql://localhost:5432/test"
          user = ""
          password = ""
        }

        redis-configuration {
          hostname = "localhost"
          port = 6379
          password = ""
        }

        authentication-configuration {
          session-duration = "30 days"
        }

        pubsub-configuration {
          type = "Doobie"

          database-configuration {
            url = "jdbc:postgresql://pubsub-db:5432/pubsub"
            user = "pubsub_user"
            password = "pubsub_pass"
          }
        }

        spa-site-renderer-configuration {
          uri = "http://spa-renderer:8000"
        }

        sentry-configuration {
          environment = "test"
          traces-sample-rate = 1.0
        }
      """

    ApiServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
      IO.delay {
        config.pubsubConfiguration.pubsubType mustBe PubsubType.Doobie
        config.pubsubConfiguration.databaseConfiguration must not be empty
        config.pubsubConfiguration.kafkaConfiguration mustBe None
        config.pubsubConfiguration.redisConfiguration mustBe None

        val dbConfig = config.pubsubConfiguration.databaseConfiguration.get
        dbConfig.url mustBe "jdbc:postgresql://pubsub-db:5432/pubsub"
        dbConfig.user mustBe "pubsub_user"
        dbConfig.password mustBe "pubsub_pass"
      }
    }
  }

  it should "fail to parse invalid configuration" in runIO {
    val invalidConfig = """invalid = "config""""

    ApiServiceConfiguration.parse[IO](ConfigSource.string(invalidConfig)).attempt.flatMap { result =>
      IO.delay {
        result.isLeft mustBe true
        result.left.exists(_.getMessage.contains("ApiServiceConfiguration")) mustBe true
      }
    }
  }

  it should "fail when required fields are missing" in runIO {
    val incompleteConfig = """
      http-configuration {
        host = "127.0.0.1"
        port = 80
      }
    """

    ApiServiceConfiguration.parse[IO](ConfigSource.string(incompleteConfig)).attempt.flatMap { result =>
      IO.delay {
        result.isLeft mustBe true
      }
    }
  }

  it should "parse with http-proxy-configuration present" in runIO {
    val configSource =
      s"""
        http-configuration {
          host = "127.0.0.1"
          port = 80
          allowed-origins = "*.localhost"
        }

        storage-configuration {
          video-folder = "./videos"
          image-folder = "./images"
          other-video-folders = ""
        }

        database-configuration {
          url = "jdbc:postgresql://localhost:5432/test"
          user = ""
          password = ""
        }

        redis-configuration {
          hostname = "localhost"
          port = 6379
          password = ""
        }

        authentication-configuration {
          session-duration = "30 days"
        }

        pubsub-configuration {
          type = "Redis"

          redis-configuration {
            hostname = "localhost"
            port = 6379
            password = ""
          }
        }

        spa-site-renderer-configuration {
          uri = "http://spa-renderer:8000"
        }

        sentry-configuration {
          environment = "test"
          traces-sample-rate = 1.0
        }

        http-proxy-configuration {
          proxy-url = "http://forward-proxy:3128"
        }
      """

    ApiServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
      IO.delay {
        config.httpProxyConfiguration mustBe Some(HttpProxyConfiguration(uri"http://forward-proxy:3128"))
        config.httpProxyConfiguration.get.proxyUrl.host.map(_.renderString) mustBe Some("forward-proxy")
        config.httpProxyConfiguration.get.proxyUrl.port mustBe Some(3128)
      }
    }
  }

  it should "parse with http-proxy-configuration absent as None" in runIO {
    val configSource =
      s"""
        http-configuration {
          host = "127.0.0.1"
          port = 80
          allowed-origins = "*.localhost"
        }

        storage-configuration {
          video-folder = "./videos"
          image-folder = "./images"
          other-video-folders = ""
        }

        database-configuration {
          url = "jdbc:postgresql://localhost:5432/test"
          user = ""
          password = ""
        }

        redis-configuration {
          hostname = "localhost"
          port = 6379
          password = ""
        }

        authentication-configuration {
          session-duration = "30 days"
        }

        pubsub-configuration {
          type = "Redis"

          redis-configuration {
            hostname = "localhost"
            port = 6379
            password = ""
          }
        }

        spa-site-renderer-configuration {
          uri = "http://spa-renderer:8000"
        }

        sentry-configuration {
          environment = "test"
          traces-sample-rate = 1.0
        }
      """

    ApiServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
      IO.delay {
        config.httpProxyConfiguration mustBe None
      }
    }
  }

  it should "parse with http-proxy-configuration using HTTPS proxy URL" in runIO {
    val configSource =
      s"""
        http-configuration {
          host = "127.0.0.1"
          port = 80
          allowed-origins = "*.localhost"
        }

        storage-configuration {
          video-folder = "./videos"
          image-folder = "./images"
          other-video-folders = ""
        }

        database-configuration {
          url = "jdbc:postgresql://localhost:5432/test"
          user = ""
          password = ""
        }

        redis-configuration {
          hostname = "localhost"
          port = 6379
          password = ""
        }

        authentication-configuration {
          session-duration = "30 days"
        }

        pubsub-configuration {
          type = "Redis"

          redis-configuration {
            hostname = "localhost"
            port = 6379
            password = ""
          }
        }

        spa-site-renderer-configuration {
          uri = "http://spa-renderer:8000"
        }

        sentry-configuration {
          environment = "test"
          traces-sample-rate = 1.0
        }

        http-proxy-configuration {
          proxy-url = "https://secure-proxy.corp.net:8443"
        }
      """

    ApiServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
      IO.delay {
        config.httpProxyConfiguration mustBe Some(HttpProxyConfiguration(uri"https://secure-proxy.corp.net:8443"))
      }
    }
  }

  it should "fail to parse when http-proxy-configuration block is present but proxy-url is missing" in runIO {
    val configSource =
      s"""
        http-configuration {
          host = "127.0.0.1"
          port = 80
          allowed-origins = "*.localhost"
        }

        storage-configuration {
          video-folder = "./videos"
          image-folder = "./images"
          other-video-folders = ""
        }

        database-configuration {
          url = "jdbc:postgresql://localhost:5432/test"
          user = ""
          password = ""
        }

        redis-configuration {
          hostname = "localhost"
          port = 6379
          password = ""
        }

        authentication-configuration {
          session-duration = "30 days"
        }

        pubsub-configuration {
          type = "Redis"

          redis-configuration {
            hostname = "localhost"
            port = 6379
            password = ""
          }
        }

        spa-site-renderer-configuration {
          uri = "http://spa-renderer:8000"
        }

        sentry-configuration {
          environment = "test"
          traces-sample-rate = 1.0
        }

        http-proxy-configuration {
        }
      """

    ApiServiceConfiguration.parse[IO](ConfigSource.string(configSource)).attempt.flatMap { result =>
      IO.delay {
        result.isLeft mustBe true
        result.left.exists(_.getMessage.contains("proxy-url")) mustBe true
      }
    }
  }

  // The specs above read inline fixtures, so these check the configuration that actually ships. The proxy URL is
  // needed because the packaged http-proxy-configuration block is always present.
  private val RequiredVariables =
    Map(
      "SPA_SITE_RENDERER" -> "http://spa-renderer:8000",
      "HTTP_PROXY_URL" -> "http://forward-proxy:8888",
      "PUBSUB_TYPE" -> "doobie"
    )

  "The packaged application.conf" should "read the database URL from DATABASE_URL, for the messaging database too" in
    runIO {
      val databaseUrl = "jdbc:postgresql://postgres:5432/video-downloader"

      ApiServiceConfiguration
        .parse[IO](PackagedConfiguration(RequiredVariables + ("DATABASE_URL" -> databaseUrl)))
        .map { configuration =>
          configuration.databaseConfiguration.url mustBe databaseUrl
          configuration.pubsubConfiguration.databaseConfiguration.map(_.url) mustBe Some(databaseUrl)
        }
    }

  it should "fail without DATABASE_URL, since there is no default database" in runIO {
    ApiServiceConfiguration.parse[IO](PackagedConfiguration(RequiredVariables)).attempt.map { result =>
      val message = result.left.map(_.getMessage).left.getOrElse("")

      // Each block on its own, since a default in either one would let the app start against the wrong database
      message must include("at 'database-configuration.url'")
      message must include("at 'pubsub-configuration.database-configuration.url'")
    }
  }

  it should "serve metrics on port 9002, unless METRICS_PORT is set" in runIO {
    val variables = RequiredVariables + ("DATABASE_URL" -> "jdbc:postgresql://postgres:5432/video-downloader")

    for {
      default <- ApiServiceConfiguration.parse[IO](PackagedConfiguration(variables))
      configured <- ApiServiceConfiguration.parse[IO](PackagedConfiguration(variables + ("METRICS_PORT" -> "9999")))
    } yield {
      default.metricsConfiguration.port.value mustBe 9002
      configured.metricsConfiguration.port.value mustBe 9999
    }
  }

  it should "use passkeys on localhost, unless a relying party ID and origins are set" in runIO {
    val variables = RequiredVariables + ("DATABASE_URL" -> "jdbc:postgresql://postgres:5432/video-downloader")

    val passkeyVariables =
      Map("PASSKEY_RELYING_PARTY_ID" -> "videos.ruchij.com", "PASSKEY_ORIGINS" -> "https://a.example;https://b.example")

    for {
      default <- ApiServiceConfiguration.parse[IO](PackagedConfiguration(variables))
      configured <- ApiServiceConfiguration.parse[IO](PackagedConfiguration(variables ++ passkeyVariables))
    } yield {
      default.authenticationConfiguration mustBe
        AuthenticationConfiguration(30 days, "localhost", Set("https://localhost", "http://localhost:5173"))
      configured.authenticationConfiguration mustBe
        AuthenticationConfiguration(30 days, "videos.ruchij.com", Set("https://a.example", "https://b.example"))
    }
  }
}
