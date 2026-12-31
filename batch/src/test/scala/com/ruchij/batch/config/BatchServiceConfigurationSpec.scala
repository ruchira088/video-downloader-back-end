package com.ruchij.batch.config

import cats.effect.IO
import com.ruchij.batch.services.email.EmailService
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

import scala.concurrent.duration.*

class BatchServiceConfigurationSpec extends AnyFlatSpec with Matchers {

  private val baseConfigSource =
    s"""
        worker-configuration {
          owner = "test-suite"
          owner = $${?HOSTNAME}

          max-concurrent-downloads = 10
          max-concurrent-downloads = $${?MAX_CONCURRENT_DOWNLOADS}

          start-time = "00:00"
          start-time = $${?START_TIME}

          end-time = "00:00"
          end-time = $${?END_TIME}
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
          url = $${?DATABASE_URL}

          user = "my-user"
          user = $${?DATABASE_USER}

          password = "my-password"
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
          dsn = "https://key@sentry.io/456"
          environment = "test"
          traces-sample-rate = 0.5
        }
      """

  "BatchServiceConfiguration.parse" should "parse the ConfigObjectSource" in runIO {
    val configSource = baseConfigSource

    val expectedBatchServiceConfiguration =
      BatchServiceConfiguration(
        StorageConfiguration("./videos", "./images", List("./video-folder-1", "./video-folder-2")),
        WorkerConfiguration(10, java.time.LocalTime.MIDNIGHT, java.time.LocalTime.MIDNIGHT, "test-suite"),
        DatabaseConfiguration("jdbc:postgresql://localhost:5432/video-downloader", "my-user", "my-password"),
        PubsubConfiguration(
          PubsubType.Kafka,
          Some(KafkaConfiguration("local", "kafka-cluster:9092", uri"http://kafka-cluster:8081")),
          None,
          None
        ),
        RedisConfiguration("localhost", 6379, Some("redis-password")),
        SpaSiteRendererConfiguration(uri"http://spa-renderer-service:8000"),
        SentryConfiguration(Some("https://key@sentry.io/456"), "test", 0.5),
        None
      )

    BatchServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { batchServiceConfiguration =>
      IO.delay {
        batchServiceConfiguration mustBe expectedBatchServiceConfiguration
      }
    }
  }

  it should "default the retry configuration when the block is absent" in runIO {
    BatchServiceConfiguration.parse[IO](ConfigSource.string(baseConfigSource)).flatMap { configuration =>
      IO.delay { configuration.retryConfiguration mustBe RetryConfiguration.Default }
    }
  }

  it should "parse the retry configuration" in runIO {
    val configSource =
      baseConfigSource +
        """
          retry-configuration {
            max-attempts = 3
            base-delay = 30 seconds
            max-delay = 10 minutes
          }
        """

    BatchServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { configuration =>
      IO.delay {
        configuration.retryConfiguration mustBe RetryConfiguration(3, 30.seconds, 10.minutes)
      }
    }
  }

  it should "parse with Redis pubsub configuration" in runIO {
    val configSource =
      s"""
        worker-configuration {
          owner = "test"
          max-concurrent-downloads = 5
          start-time = "00:00"
          end-time = "00:00"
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

        pubsub-configuration {
          type = "Redis"

          redis-configuration {
            hostname = "redis-pubsub"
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

    BatchServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
      IO.delay {
        config.pubsubConfiguration.pubsubType mustBe PubsubType.Redis
        config.pubsubConfiguration.redisConfiguration must not be empty
        config.pubsubConfiguration.kafkaConfiguration mustBe None
        config.pubsubConfiguration.databaseConfiguration mustBe None

        val redisConfig = config.pubsubConfiguration.redisConfiguration.get
        redisConfig.hostname mustBe "redis-pubsub"
        redisConfig.port mustBe 6380
      }
    }
  }

  it should "parse with Doobie pubsub configuration" in runIO {
    val configSource =
      s"""
        worker-configuration {
          owner = "test"
          max-concurrent-downloads = 5
          start-time = "00:00"
          end-time = "00:00"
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

    BatchServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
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

  it should "fail to parse invalid config" in runIO {
    val invalidConfig = """
      invalid = "config"
    """

    BatchServiceConfiguration
      .parse[IO](ConfigSource.string(invalidConfig))
      .attempt
      .flatMap { result =>
        IO.delay {
          result.isLeft mustBe true
        }
      }
  }

  it should "handle missing required fields" in runIO {
    val incompleteConfig = """
      worker-configuration {
        max-concurrent-downloads = 10
      }
    """

    BatchServiceConfiguration
      .parse[IO](ConfigSource.string(incompleteConfig))
      .attempt
      .flatMap { result =>
        IO.delay {
          result.isLeft mustBe true
        }
      }
  }

  it should "parse with http-proxy-configuration present" in runIO {
    val configSource =
      s"""
        worker-configuration {
          owner = "test"
          max-concurrent-downloads = 5
          start-time = "00:00"
          end-time = "00:00"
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

    BatchServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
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
        worker-configuration {
          owner = "test"
          max-concurrent-downloads = 5
          start-time = "00:00"
          end-time = "00:00"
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

    BatchServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
      IO.delay {
        config.httpProxyConfiguration mustBe None
      }
    }
  }

  it should "parse with http-proxy-configuration using IP address proxy" in runIO {
    val configSource =
      s"""
        worker-configuration {
          owner = "test"
          max-concurrent-downloads = 5
          start-time = "00:00"
          end-time = "00:00"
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
          proxy-url = "http://10.0.0.50:8080"
        }
      """

    BatchServiceConfiguration.parse[IO](ConfigSource.string(configSource)).flatMap { config =>
      IO.delay {
        config.httpProxyConfiguration mustBe Some(HttpProxyConfiguration(uri"http://10.0.0.50:8080"))
        config.httpProxyConfiguration.get.proxyUrl.port mustBe Some(8080)
      }
    }
  }

  it should "fail to parse when http-proxy-configuration block is present but proxy-url is missing" in runIO {
    val configSource =
      s"""
        worker-configuration {
          owner = "test"
          max-concurrent-downloads = 5
          start-time = "00:00"
          end-time = "00:00"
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

    BatchServiceConfiguration.parse[IO](ConfigSource.string(configSource)).attempt.flatMap { result =>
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

      BatchServiceConfiguration
        .parse[IO](PackagedConfiguration(RequiredVariables + ("DATABASE_URL" -> databaseUrl)))
        .map { configuration =>
          configuration.databaseConfiguration.url mustBe databaseUrl
          configuration.pubsubConfiguration.databaseConfiguration.map(_.url) mustBe Some(databaseUrl)
        }
    }

  it should "fail without DATABASE_URL, since there is no default database" in runIO {
    BatchServiceConfiguration.parse[IO](PackagedConfiguration(RequiredVariables)).attempt.map { result =>
      val message = result.left.map(_.getMessage).left.getOrElse("")

      // Each block on its own, since a default in either one would let the app start against the wrong database
      message must include("at 'database-configuration.url'")
      message must include("at 'pubsub-configuration.database-configuration.url'")
    }
  }

  it should "serve metrics on port 9003, unless METRICS_PORT is set" in runIO {
    val variables = RequiredVariables + ("DATABASE_URL" -> "jdbc:postgresql://postgres:5432/video-downloader")

    for {
      default <- BatchServiceConfiguration.parse[IO](PackagedConfiguration(variables))
      configured <- BatchServiceConfiguration.parse[IO](PackagedConfiguration(variables + ("METRICS_PORT" -> "9999")))
    } yield {
      default.metricsConfiguration.port.value mustBe 9003
      configured.metricsConfiguration.port.value mustBe 9999
    }
  }

  it should "use Mailpit locally and require HTTPS for SES with SDK-managed credentials" in runIO {
    val variables = RequiredVariables + ("DATABASE_URL" -> "jdbc:postgresql://postgres:5432/video-downloader")
    val production = variables ++ Map(
      "EMAIL_PROVIDER" -> "ses",
      "EMAIL_SENDER" -> "no-reply@ruchij.com",
      "PASSWORD_RESET_URL" -> "https://api.example.com/users/reset-password",
      "SES_REGION" -> "us-east-2"
    )
    for {
      local <- BatchServiceConfiguration.parse[IO](PackagedConfiguration(variables))
      config <- BatchServiceConfiguration.parse[IO](PackagedConfiguration(production)).map(_.emailConfiguration)
      _ <- EmailService.create[IO](config).use_
      localSender <- EmailService.create[IO](config.copy(sender = local.emailConfiguration.sender)).use_.attempt
      insecure <- EmailService.create[IO](config.copy(resetUrl = "http://example.com")).use_.attempt
      typo <- EmailService.create[IO](config.copy(provider = "unknown")).use_.attempt
    } yield {
      local.emailConfiguration mustBe EmailConfiguration()
      config.provider mustBe "ses"
      config.sesRegion mustBe "us-east-2"
      localSender.isLeft mustBe true
      insecure.isLeft mustBe true
      typo.isLeft mustBe true
    }
  }
}
