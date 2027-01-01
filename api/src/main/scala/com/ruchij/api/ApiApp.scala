package com.ruchij.api

import cats.Parallel
import cats.effect.*
import cats.effect.kernel.Async
import cats.effect.std.Dispatcher
import cats.implicits.*
import cats.~>
import com.eed3si9n.ruchij.api.BuildInfo
import com.ruchij.api.config.ApiServiceConfiguration
import com.ruchij.api.daos.credentials.DoobieCredentialsDao
import com.ruchij.api.daos.passkey.DoobiePasskeyDao
import com.ruchij.api.daos.playlist.DoobiePlaylistDao
import com.ruchij.core.daos.resettoken.DoobieCredentialsResetTokenDao
import com.ruchij.api.daos.user.DoobieUserDao
import com.ruchij.api.models.ApiMessageBrokers
import com.ruchij.api.services.asset.AssetServiceImpl
import com.ruchij.api.services.authentication.*
import com.ruchij.api.services.authentication.models.AuthenticationToken
import com.ruchij.api.services.authentication.models.AuthenticationToken.AuthenticationKeySpace
import com.ruchij.api.services.background.BackgroundServiceImpl
import com.ruchij.api.services.detection.ApiDuplicateDetectionServiceImpl
import com.ruchij.api.services.fallback.aws.{FallbackSyncAwsClients, SqsFallbackSyncTransport}
import com.ruchij.api.services.fallback.models.FallbackSyncRequest
import com.ruchij.api.services.fallback.{
  FallbackSync,
  FallbackSyncCoordination,
  FallbackSyncRequester,
  FallbackSyncResources,
  FallbackUserRevoker,
  PublishingFallbackSyncRequester,
  TransportFallbackUserRevoker
}
import com.ruchij.api.services.hashing.BCryptPasswordHashingService
import com.ruchij.api.services.health.HealthServiceImpl
import com.ruchij.api.services.health.models.kv.HealthCheckKey
import com.ruchij.api.services.health.models.kv.HealthCheckKey.HealthCheckKeySpace
import com.ruchij.api.services.health.models.messaging.HealthCheckMessage
import com.ruchij.api.services.passkey.models.PasskeyCeremony.given
import com.ruchij.api.services.passkey.{MeteredPasskeyService, PasskeyService, PasskeyServiceImpl}
import com.ruchij.api.services.playlist.PlaylistServiceImpl
import com.ruchij.api.services.scheduling.ApiSchedulingServiceImpl
import com.ruchij.api.services.scheduling.models.ScheduledVideoDeletion
import com.ruchij.api.services.user.{FallbackRevokingUserService, UserServiceImpl}
import com.ruchij.api.services.video.ApiVideoServiceImpl
import com.ruchij.api.web.Routes
import com.ruchij.core.commands.ScanVideosCommand
import com.ruchij.core.daos.doobie.DoobieTransactor
import com.ruchij.core.daos.duplicate.DoobieDuplicateVideoDao
import com.ruchij.core.daos.hash.DoobieVideoPerceptualHashDao
import com.ruchij.core.daos.permission.DoobieVideoPermissionDao
import com.ruchij.core.daos.resource.DoobieFileResourceDao
import com.ruchij.core.daos.scheduling.DoobieSchedulingDao
import com.ruchij.core.daos.scheduling.models.ScheduledVideoDownload
import com.ruchij.core.daos.snapshot.DoobieSnapshotDao
import com.ruchij.core.daos.title.DoobieVideoTitleDao
import com.ruchij.core.daos.video.DoobieVideoDao
import com.ruchij.core.daos.videometadata.DoobieVideoMetadataDao
import com.ruchij.core.daos.videowatchhistory.DoobieVideoWatchHistoryDao
import com.ruchij.core.kv.codecs.KVDecoder.given
import com.ruchij.core.kv.codecs.KVEncoder.given
import com.ruchij.core.kv.{KeySpacedKeyValueStore, KeyValueStore, RedisKeyValueStore}
import com.ruchij.core.logging.Logger
import com.ruchij.core.messaging.{BackgroundPublisher, PubSub}
import com.ruchij.core.messaging.models.{PasswordResetRequested, VideoWatchMetric}
import com.ruchij.core.monitoring.Sentry
import com.ruchij.core.monitoring.metrics.*
import com.ruchij.core.services.cli.CliCommandRunnerImpl
import com.ruchij.core.services.config.models.ApiConfigKey
import com.ruchij.core.services.config.models.ApiConfigKey.ApiConfigKeySpace
import com.ruchij.core.services.config.models.SharedConfigKey
import com.ruchij.core.services.config.models.SharedConfigKey.SharedConfigKeySpace
import com.ruchij.core.services.config.{ConfigurationService, ConfigurationServiceImpl}
import com.ruchij.core.services.download.Http4sDownloadService
import com.ruchij.core.services.hashing.MurmurHash3Service
import com.ruchij.core.services.renderer.SpaSiteRendererImpl
import com.ruchij.core.services.repository.{FileRepositoryService, PathFileTypeDetector, RepositoryService}
import com.ruchij.core.services.scheduling.models.{DownloadProgress, WorkerStatusUpdate}
import com.ruchij.core.services.video.{
  VideoAnalysisServiceImpl,
  VideoServiceImpl,
  VideoWatchHistoryServiceImpl,
  YouTubeVideoDownloaderImpl
}
import com.ruchij.core.types.{Clock, RandomGenerator}
import com.ruchij.core.utils.Clients
import doobie.free.connection.ConnectionIO
import doobie.hikari.HikariTransactor
import fs2.compression.Compression
import fs2.io.file.Files
import org.apache.tika.Tika
import org.http4s.HttpApp
import org.http4s.client.Client
import org.http4s.ember.server.EmberServerBuilder
import pureconfig.ConfigSource

import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.DurationInt
import scala.language.postfixOps

object ApiApp extends IOApp {
  private val logger = Logger[ApiApp.type]

  override def run(args: List[String]): IO[ExitCode] =
    for {
      _ <- logger.info[IO](BuildInfo.toString)

      configObjectSource <- IO.delay(ConfigSource.defaultApplication)
      apiServiceConfiguration <- ApiServiceConfiguration.parse[IO](configObjectSource)

      _ <- PrometheusMetrics
        .create[IO]("api")
        .flatTap(MetricsServer.create[IO](apiServiceConfiguration.metricsConfiguration, _))
        .flatMap(prometheusMetrics => create[IO](apiServiceConfiguration, prometheusMetrics.metrics))
        .flatMap { httpApp =>
          EmberServerBuilder
            .default[IO]
            .withHttpApp(httpApp)
            .withHost(apiServiceConfiguration.httpConfiguration.host)
            .withPort(apiServiceConfiguration.httpConfiguration.port)
            .withShutdownTimeout(10 seconds)
            .build
        }
        .use(_ => IO.never)
    } yield ExitCode.Success

  def create[F[_]: Async: Parallel: Clock: Files: Compression](
    apiServiceConfiguration: ApiServiceConfiguration,
    metrics: Metrics[F]
  ): Resource[F, HttpApp[F]] =
    for {
      _ <- Sentry.init[F](apiServiceConfiguration.sentryConfiguration)
      hikariTransactor <- DoobieTransactor.create[F](apiServiceConfiguration.databaseConfiguration, metrics)

      proxiedHttpClient <- Clients
        .create[F](apiServiceConfiguration.httpProxyConfiguration)
        .map(MeteredClient(metrics, "proxied", _))
      httpClient <- Clients.create[F](None).map(MeteredClient(metrics, "direct", _))
      redisKeyValueStore <- RedisKeyValueStore.create[F](apiServiceConfiguration.redisConfiguration)
      pubSubProvider <- PubSub
        .provider[F](apiServiceConfiguration.pubsubConfiguration)
        .map(new MeteredPubSubProvider[F](metrics, _))
      downloadProgressPubSub <- pubSubProvider.pubSub[DownloadProgress]
      scheduledVideoDownloadPubSub <- pubSubProvider.pubSub[ScheduledVideoDownload]
      scheduledVideoDeletionPubSub <- pubSubProvider.pubSub[ScheduledVideoDeletion]
      healthCheckPubSub <- pubSubProvider.pubSub[HealthCheckMessage]
      passwordResetPublisher <- pubSubProvider.pubSub[PasswordResetRequested]
      // Videos must keep playing while the message broker is slow or unavailable
      videoWatchMetricsPublisher <- pubSubProvider.pubSub[VideoWatchMetric].flatMap(BackgroundPublisher.create(_))
      workerStatusUpdatePublisher <- pubSubProvider.pubSub[WorkerStatusUpdate]
      scanVideoCommandPublisher <- pubSubProvider.pubSub[ScanVideosCommand]
      dispatcher <- Dispatcher.parallel[F]

      fallbackSyncSettings <- Resource.eval(apiServiceConfiguration.fallbackSyncConfiguration.settings.liftTo[F])
      fallbackSyncResources <- fallbackSyncSettings.traverse { settings =>
        for {
          awsClients <- FallbackSyncAwsClients.create[F](settings)
          fallbackSyncRequestPubSub <- pubSubProvider.pubSub[FallbackSyncRequest]
          scheduledVideoDownloadSubscriber <- pubSubProvider.pubSub[ScheduledVideoDownload]
        } yield FallbackSyncResources(settings, awsClients, fallbackSyncRequestPubSub, scheduledVideoDownloadSubscriber)
      }

      messageBrokers = ApiMessageBrokers(
        downloadProgressPubSub,
        scheduledVideoDownloadPubSub,
        scheduledVideoDeletionPubSub,
        healthCheckPubSub,
        workerStatusUpdatePublisher,
        scanVideoCommandPublisher,
        passwordResetPublisher,
        videoWatchMetricsPublisher
      )

      httpApp <- program[F](
        hikariTransactor,
        proxiedHttpClient,
        httpClient,
        redisKeyValueStore,
        messageBrokers,
        dispatcher,
        apiServiceConfiguration,
        fallbackSyncResources,
        metrics
      )
    } yield httpApp

  def program[F[_]: Async: Clock: Files: Compression](
    hikariTransactor: HikariTransactor[F],
    proxiedHttpClient: Client[F],
    httpClient: Client[F],
    keyValueStore: KeyValueStore[F],
    messageBrokers: ApiMessageBrokers[F],
    dispatcher: Dispatcher[F],
    apiServiceConfiguration: ApiServiceConfiguration,
    fallbackSyncResources: Option[FallbackSyncResources[F]],
    metrics: Metrics[F]
  ): Resource[F, HttpApp[F]] = {
    // Every service names itself, so that the time spent in the database can be told apart by service
    def withTransaction[A](component: String)(service: (ConnectionIO ~> F) ?=> A): A =
      service(using MeteredTransaction(metrics, component, hikariTransactor.trans))

    def meteredKeyValueStore(keySpace: String): KeyValueStore[F] =
      new MeteredKeyValueStore[F](metrics, keySpace, keyValueStore)

    val healthCheckKeyStore: KeySpacedKeyValueStore[F, HealthCheckKey, Instant] =
      new KeySpacedKeyValueStore(HealthCheckKeySpace, meteredKeyValueStore(HealthCheckKeySpace.name))

    val authenticationKeyStore
      : KeySpacedKeyValueStore[F, AuthenticationToken.AuthenticationTokenKey, AuthenticationToken] =
      new KeySpacedKeyValueStore(AuthenticationKeySpace, meteredKeyValueStore(AuthenticationKeySpace.name))

    val apiConfigurationService: ConfigurationService[F, ApiConfigKey] =
      new ConfigurationServiceImpl[F, ApiConfigKey, ApiConfigKey[?]](
        new KeySpacedKeyValueStore[F, ApiConfigKey[?], String](
          ApiConfigKeySpace,
          meteredKeyValueStore(ApiConfigKeySpace.name)
        )
      )

    val sharedConfigurationService: ConfigurationService[F, SharedConfigKey] =
      new ConfigurationServiceImpl[F, SharedConfigKey, SharedConfigKey[?]](
        new KeySpacedKeyValueStore[F, SharedConfigKey[?], String](
          SharedConfigKeySpace,
          meteredKeyValueStore(SharedConfigKeySpace.name)
        )
      )

    val fileTypeDetector = new PathFileTypeDetector[F](new Tika())

    val repositoryService: RepositoryService[F] = new FileRepositoryService[F](fileTypeDetector)
    val downloadService: Http4sDownloadService[F] = new Http4sDownloadService[F](proxiedHttpClient, repositoryService)
    val hashingService: MurmurHash3Service[F] = new MurmurHash3Service[F]
    val passwordHashingService = new BCryptPasswordHashingService[F]
    val cliCommandRunner = new MeteredCliCommandRunner[F](metrics, new CliCommandRunnerImpl[F](dispatcher))

    val authenticationService: AuthenticationService[F] =
      new MeteredAuthenticationService[F](
        metrics,
        withTransaction("authentication") {
          new AuthenticationServiceImpl[F, ConnectionIO](
            authenticationKeyStore,
            passwordHashingService,
            DoobieUserDao,
            DoobieCredentialsDao,
            apiServiceConfiguration.authenticationConfiguration.sessionDuration
          )
        }
      )

    val passkeyService: PasskeyService[F] =
      new MeteredPasskeyService[F](
        metrics,
        withTransaction("passkeys") {
          new PasskeyServiceImpl[F, ConnectionIO](
            authenticationKeyStore,
            new KeySpacedKeyValueStore(LoginCeremonyKeySpace, meteredKeyValueStore(LoginCeremonyKeySpace.name)),
            new KeySpacedKeyValueStore(
              RegistrationCeremonyKeySpace,
              meteredKeyValueStore(RegistrationCeremonyKeySpace.name)
            ),
            passwordHashingService,
            DoobieUserDao,
            DoobieCredentialsDao,
            DoobiePasskeyDao,
            new SessionIssuer[F](
              authenticationKeyStore,
              apiServiceConfiguration.authenticationConfiguration.sessionDuration
            ),
            apiServiceConfiguration.authenticationConfiguration.passkeyRelyingPartyId,
            apiServiceConfiguration.authenticationConfiguration.passkeyOrigins
          )
        }
      )

    val youTubeVideoDownloader = new YouTubeVideoDownloaderImpl[F](
      cliCommandRunner,
      proxiedHttpClient,
      apiServiceConfiguration.httpProxyConfiguration
    )

    val spaSiteRenderer =
      new SpaSiteRendererImpl[F](httpClient, apiServiceConfiguration.spaSiteRendererConfiguration)

    val videoAnalysisService: VideoAnalysisServiceImpl[F, ConnectionIO] =
      withTransaction("video-analysis") {
        new VideoAnalysisServiceImpl[F, ConnectionIO](
          hashingService,
          downloadService,
          youTubeVideoDownloader,
          proxiedHttpClient,
          spaSiteRenderer,
          cliCommandRunner,
          DoobieVideoMetadataDao,
          DoobieFileResourceDao,
          apiServiceConfiguration.storageConfiguration
        )
      }

    val videoService =
      withTransaction("videos") {
        new VideoServiceImpl[F, ConnectionIO](
          repositoryService,
          DoobieVideoDao,
          DoobieVideoWatchHistoryDao,
          DoobieSnapshotDao,
          DoobieFileResourceDao,
          DoobieVideoTitleDao,
          DoobieVideoPermissionDao,
          DoobieSchedulingDao
        )
      }

    val apiDuplicateDetectionService =
      withTransaction("duplicate-detection") {
        new ApiDuplicateDetectionServiceImpl[F, ConnectionIO](DoobieDuplicateVideoDao, DoobieVideoPerceptualHashDao)
      }

    // Sync disabled: a requester that does nothing, so the services behave exactly as they did before fallback sync
    val fallbackSyncRequester: FallbackSyncRequester[F] =
      fallbackSyncResources.fold(FallbackSyncRequester.noOp[F]) { resources =>
        new PublishingFallbackSyncRequester[F](
          resources.fallbackSyncRequestPubSub,
          new FallbackSyncCoordination[F](meteredKeyValueStore("fallback-sync")).markReconcileNeeded
        )
      }

    val apiVideoService = withTransaction("videos") {
      new ApiVideoServiceImpl[F, ConnectionIO](
        videoService,
        apiDuplicateDetectionService,
        messageBrokers.scanVideosCommandPublisher,
        fallbackSyncRequester,
        sharedConfigurationService,
        DoobieVideoDao,
        DoobieVideoMetadataDao,
        DoobieSnapshotDao,
        DoobieVideoTitleDao,
        DoobieVideoPermissionDao,
        DoobieVideoWatchHistoryDao
      )
    }

    val playlistDao = new DoobiePlaylistDao(DoobieVideoDao)

    val playlistService = withTransaction("playlists") {
      new PlaylistServiceImpl[F, ConnectionIO](
        playlistDao,
        DoobieFileResourceDao,
        repositoryService,
        apiServiceConfiguration.storageConfiguration
      )
    }

    val assetService =
      withTransaction("assets") {
        new AssetServiceImpl[F, ConnectionIO](
          DoobieFileResourceDao,
          DoobieSnapshotDao,
          DoobieVideoDao,
          DoobieVideoMetadataDao,
          playlistDao,
          repositoryService,
          messageBrokers.videoWatchMetricsPublisher
        )
      }

    val schedulingService = withTransaction("scheduling") {
      new ApiSchedulingServiceImpl[F, ConnectionIO](
        videoAnalysisService,
        messageBrokers.scheduledVideoDownloadPubSub,
        messageBrokers.scheduledVideoDeletionPubSub,
        messageBrokers.workerStatusUpdatesPublisher,
        fallbackSyncRequester,
        apiConfigurationService,
        DoobieSchedulingDao,
        DoobieVideoTitleDao,
        DoobieVideoPermissionDao
      )
    }

    // Sync disabled: nothing to revoke, as no user can have signed up to a fallback this API syncs with
    val fallbackUserRevoker: FallbackUserRevoker[F] =
      fallbackSyncResources.fold(FallbackUserRevoker.noOp[F]) { resources =>
        new TransportFallbackUserRevoker[F](
          new SqsFallbackSyncTransport[F](resources.awsClients.sqs, resources.settings.mainToFallbackQueueUrl)
        )
      }

    val userService = new FallbackRevokingUserService[F](
      withTransaction("users") {
        new UserServiceImpl[F, ConnectionIO](
          passwordHashingService,
          DoobieUserDao,
          DoobieCredentialsDao,
          DoobiePasskeyDao,
          DoobieCredentialsResetTokenDao,
          DoobieVideoTitleDao,
          DoobieVideoPermissionDao,
          playlistDao,
          DoobieFileResourceDao,
          repositoryService,
          fallbackSyncRequester
        )
      },
      fallbackUserRevoker
    )

    val videoWatchHistoryService =
      withTransaction("watch-history") {
        new VideoWatchHistoryServiceImpl[F, ConnectionIO](DoobieVideoWatchHistoryDao)
      }

    for {
      instanceId <- Resource.eval(RandomGenerator[F, UUID].generate.map(_.toString))

      backgroundService <- Resource.eval {
        BackgroundServiceImpl.create[F](
          schedulingService,
          messageBrokers.downloadProgressSubscriber,
          messageBrokers.healthCheckPubSub,
          messageBrokers.scheduledVideoDownloadPubSub,
          messageBrokers.scheduledVideoDeletionPubSub,
          s"background-$instanceId"
        )
      }

      healthService = withTransaction("health") {
        new HealthServiceImpl[F](
          repositoryService,
          healthCheckKeyStore,
          backgroundService.healthChecks,
          messageBrokers.healthCheckPubSub,
          youTubeVideoDownloader,
          proxiedHttpClient,
          httpClient,
          apiServiceConfiguration.storageConfiguration,
          apiServiceConfiguration.spaSiteRendererConfiguration
        )
      }

      _ <- Resource.make(backgroundService.run)(_.cancel)

      // Part of the app's resource, so releasing it stops fallback sync before the AWS clients it uses are closed
      _ <- fallbackSyncResources.traverse_ { resources =>
        Spawn[F].background {
          withTransaction("fallback-sync") {
            FallbackSync
              .stream[F](resources, meteredKeyValueStore("fallback-sync"), schedulingService, instanceId)
              .compile
              .drain
          }
        }
      }

    } yield Routes(
      userService,
      email =>
        (RandomGenerator[F, UUID].generate, Clock[F].timestamp)
          .mapN { (id, now) =>
            PasswordResetRequested(email.value, id.toString, now)
          }
          .flatMap(messageBrokers.passwordResetPublisher.publishOne),
      apiVideoService,
      videoAnalysisService,
      schedulingService,
      playlistService,
      assetService,
      videoWatchHistoryService,
      healthService,
      authenticationService,
      passkeyService,
      backgroundService.downloadProgress,
      backgroundService.updates,
      backgroundService.deletions,
      apiDuplicateDetectionService,
      apiServiceConfiguration.httpConfiguration.allowedOriginHosts,
      metrics
    )
  }

}
