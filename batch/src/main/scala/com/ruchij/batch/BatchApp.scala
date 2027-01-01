package com.ruchij.batch

import cats.{Parallel, ~>}
import cats.effect.*
import cats.effect.kernel.Async
import cats.effect.std.Dispatcher
import cats.implicits.*
import com.eed3si9n.ruchij.batch.BuildInfo
import com.ruchij.batch.config.BatchServiceConfiguration
import com.ruchij.batch.services.email.{EmailService, PasswordResetEmails}
import com.ruchij.core.daos.resettoken.DoobieCredentialsResetTokenDao
import com.ruchij.batch.health.BatchHealth
import com.ruchij.batch.daos.filesync.DoobieFileSyncDao
import com.ruchij.batch.daos.scheduling.DoobieBatchSchedulingDao
import com.ruchij.batch.daos.workers.DoobieWorkerDao
import com.ruchij.batch.monitoring.{BatchJobMetrics, MeteredWorkExecutor}
import com.ruchij.batch.services.detection.BatchDuplicateDetectionServiceImpl
import com.ruchij.batch.services.enrichment.VideoEnrichmentServiceImpl
import com.ruchij.batch.services.scheduler.{Scheduler, SchedulerImpl}
import com.ruchij.batch.services.scheduling.{BatchSchedulingServiceImpl, RetryPolicy}
import com.ruchij.batch.services.snapshots.VideoSnapshotServiceImpl
import com.ruchij.batch.services.sync.SynchronizationServiceImpl
import com.ruchij.batch.services.video.BatchVideoServiceImpl
import com.ruchij.batch.services.worker.WorkExecutorImpl
import com.ruchij.core.commands.ScanVideosCommand
import com.ruchij.core.daos.doobie.DoobieTransactor
import com.ruchij.core.daos.duplicate.DoobieDuplicateVideoDao
import com.ruchij.core.daos.hash.DoobieVideoPerceptualHashDao
import com.ruchij.core.daos.messaging.DoobieMessageDao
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
import com.ruchij.core.kv.{KeySpacedKeyValueStore, RedisKeyValueStore}
import com.ruchij.core.logging.Logger
import com.ruchij.core.messaging.PubSub
import com.ruchij.core.messaging.models.{PasswordResetRequested, VideoWatchMetric}
import com.ruchij.core.monitoring.Sentry
import com.ruchij.core.monitoring.metrics.*
import com.ruchij.core.services.cli.CliCommandRunnerImpl
import com.ruchij.core.services.config.ConfigurationServiceImpl
import com.ruchij.core.services.config.models.{ApiConfigKey, SharedConfigKey}
import com.ruchij.core.services.config.models.ApiConfigKey.ApiConfigKeySpace
import com.ruchij.core.services.config.models.SharedConfigKey.SharedConfigKeySpace
import com.ruchij.core.services.download.Http4sDownloadService
import com.ruchij.core.services.hashing.{MurmurHash3Service, PerceptualHashingServiceImpl}
import com.ruchij.core.services.renderer.SpaSiteRendererImpl
import com.ruchij.core.services.repository.{FileRepositoryService, PathFileTypeDetector}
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
import doobie.implicits.*
import fs2.io.file.Files
import org.apache.tika.Tika
import org.http4s.ember.server.EmberServerBuilder
import pureconfig.ConfigSource

import java.util.UUID
import scala.util.Random

object BatchApp extends IOApp {
  private val logger = Logger[BatchApp.type]

  override def run(args: List[String]): IO[ExitCode] =
    for {
      _ <- logger.info[IO](BuildInfo.toString)

      configObjectSource <- IO.delay(ConfigSource.defaultApplication)
      batchServiceConfiguration <- BatchServiceConfiguration.parse[IO](configObjectSource)
      health <- BatchHealth.create[IO]

      _ <- Sentry
        .init[IO](batchServiceConfiguration.sentryConfiguration)
        .productR {
          EmberServerBuilder
            .default[IO]
            .withHost(batchServiceConfiguration.healthConfiguration.host)
            .withPort(batchServiceConfiguration.healthConfiguration.port)
            .withHttpApp(health.routes)
            .build
        }
        .productR(PrometheusMetrics.create[IO]("batch"))
        .flatTap(MetricsServer.create[IO](batchServiceConfiguration.metricsConfiguration, _))
        .flatMap { prometheusMetrics =>
          program[IO](batchServiceConfiguration, prometheusMetrics.metrics, Some(health))
        }
        .use { scheduler =>
          scheduler.init
            .productR(logger.info[IO]("Scheduler has started"))
            .productR {
              fs2.Stream
                .resource(health.running)
                .flatMap(_ => scheduler.run)
                .evalMap { video =>
                  logger.info[IO](s"Download completed for videoId = ${video.videoMetadata.id}")
                }
                .compile
                .drain
            }
        }
    } yield ExitCode.Success

  def program[F[_]: Async: Parallel: Clock: Files](
    batchServiceConfiguration: BatchServiceConfiguration,
    metrics: Metrics[F],
    health: Option[BatchHealth[F]] = None
  ): Resource[F, Scheduler[F]] =
    DoobieTransactor
      .create[F](batchServiceConfiguration.databaseConfiguration, metrics)
      .map(_.trans)
      .flatMap { databaseTransaction =>
        // Every service names itself, so that the time spent in the database can be told apart by service
        def withTransaction[A](component: String)(service: (ConnectionIO ~> F) ?=> A): A =
          service(using MeteredTransaction(metrics, component, databaseTransaction))

        for {
          proxiedHttpClient <- Clients
            .create[F](batchServiceConfiguration.httpProxyConfiguration)
            .map(MeteredClient(metrics, "proxied", _))
          httpClient <- Clients.create[F](None).map(MeteredClient(metrics, "direct", _))

          keyValueStore <- RedisKeyValueStore.create[F](batchServiceConfiguration.redisConfiguration)

          dispatcher <- Dispatcher.parallel[F]

          workerDao = new DoobieWorkerDao(DoobieSchedulingDao)

          cliCommandRunner = new MeteredCliCommandRunner[F](metrics, new CliCommandRunnerImpl[F](dispatcher))

          youtubeVideoDownloader = new YouTubeVideoDownloaderImpl[F](
            cliCommandRunner,
            proxiedHttpClient,
            batchServiceConfiguration.httpProxyConfiguration
          )
          spaSiteRenderer = new SpaSiteRendererImpl[F](
            httpClient,
            batchServiceConfiguration.spaSiteRendererConfiguration
          )

          fileTypeDetector = new PathFileTypeDetector[F](new Tika())

          repositoryService = new FileRepositoryService[F](fileTypeDetector)
          downloadService = new Http4sDownloadService[F](proxiedHttpClient, repositoryService)
          hashingService = new MurmurHash3Service[F]
          videoAnalysisService = withTransaction("video-analysis") {
            new VideoAnalysisServiceImpl[F, ConnectionIO](
              hashingService,
              downloadService,
              youtubeVideoDownloader,
              proxiedHttpClient,
              spaSiteRenderer,
              cliCommandRunner,
              DoobieVideoMetadataDao,
              DoobieFileResourceDao,
              batchServiceConfiguration.storageConfiguration
            )
          }

          pubSubProvider <- PubSub
            .provider[F](batchServiceConfiguration.pubsubConfiguration)
            .map(new MeteredPubSubProvider[F](metrics, _))
          _ <- health.traverse_ { batchHealth =>
            pubSubProvider.connectivityCheck.flatMap { messagingCheck =>
              Async[F].background {
                batchHealth
                  .monitor(databaseTransaction(sql"SELECT 1".query[Int].unique).void, messagingCheck)
                  .compile
                  .drain
              }.void
            }
          }
          resetSubscriber <- pubSubProvider.pubSub[PasswordResetRequested]
          emailService <- EmailService.create[F](batchServiceConfiguration.emailConfiguration)
          passwordResetEmails = withTransaction("password-reset") {
            PasswordResetEmails.stream(
              resetSubscriber,
              DoobieCredentialsResetTokenDao,
              emailService,
              batchServiceConfiguration.emailConfiguration.resetUrl
            )
          }
          downloadProgressPublisher <- pubSubProvider.pubSub[DownloadProgress]
          scheduledVideoDownloadPubSub <- pubSubProvider.pubSub[ScheduledVideoDownload]
          workerStatusUpdatesSubscriber <- pubSubProvider.pubSub[WorkerStatusUpdate]
          videoWatchMetricsSubscriber <- pubSubProvider.pubSub[VideoWatchMetric]
          scanForVideosCommandSubscriber <- pubSubProvider.pubSub[ScanVideosCommand]

          perceptualHashingService = new PerceptualHashingServiceImpl[F]

          batchSchedulingService = withTransaction("scheduling") {
            new BatchSchedulingServiceImpl[F, ConnectionIO](
              downloadProgressPublisher,
              workerStatusUpdatesSubscriber,
              scheduledVideoDownloadPubSub,
              repositoryService,
              DoobieSchedulingDao,
              DoobieBatchSchedulingDao,
              workerDao,
              DoobieVideoMetadataDao,
              DoobieFileResourceDao,
              DoobieVideoPerceptualHashDao,
              DoobieDuplicateVideoDao,
              batchServiceConfiguration.storageConfiguration,
              RetryPolicy(batchServiceConfiguration.retryConfiguration),
              RandomGenerator[F, Double](Random.nextDouble())
            )
          }

          videoService = withTransaction("videos") {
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

          batchVideoService = withTransaction("videos") {
            new BatchVideoServiceImpl[F, ConnectionIO](
              videoService,
              DoobieVideoDao,
              DoobieVideoMetadataDao,
              DoobieFileResourceDao
            )
          }

          batchDuplicateDetectionService = withTransaction("duplicate-detection") {
            new BatchDuplicateDetectionServiceImpl[F, ConnectionIO](
              perceptualHashingService,
              repositoryService,
              DoobieVideoPerceptualHashDao,
              DoobieDuplicateVideoDao,
              DoobieSnapshotDao,
              DoobieVideoDao,
              DoobieVideoPermissionDao,
              batchVideoService
            )
          }

          videoSnapshotService = new VideoSnapshotServiceImpl[F](cliCommandRunner, repositoryService, hashingService)

          videoEnrichmentService = withTransaction("video-enrichment") {
            new VideoEnrichmentServiceImpl[F, ConnectionIO](
              videoSnapshotService,
              repositoryService,
              DoobieSnapshotDao,
              DoobieFileResourceDao,
              batchServiceConfiguration.storageConfiguration
            )
          }

          videoWatchHistoryService = withTransaction("watch-history") {
            new VideoWatchHistoryServiceImpl[F, ConnectionIO](DoobieVideoWatchHistoryDao)
          }

          sharedConfigurationService = new ConfigurationServiceImpl[F, SharedConfigKey, SharedConfigKey[?]](
            new KeySpacedKeyValueStore(
              SharedConfigKeySpace,
              new MeteredKeyValueStore[F](metrics, SharedConfigKeySpace.name, keyValueStore)
            )
          )

          apiConfigurationService = new ConfigurationServiceImpl[F, ApiConfigKey, ApiConfigKey[?]](
            new KeySpacedKeyValueStore(
              ApiConfigKeySpace,
              new MeteredKeyValueStore[F](metrics, ApiConfigKeySpace.name, keyValueStore)
            )
          )

          synchronizationService = withTransaction("video-sync") {
            new SynchronizationServiceImpl[F, repositoryService.BackedType, ConnectionIO](
              repositoryService,
              DoobieFileResourceDao,
              DoobieVideoMetadataDao,
              DoobieSchedulingDao,
              DoobieFileSyncDao,
              DoobieVideoDao,
              DoobieSnapshotDao,
              batchVideoService,
              videoEnrichmentService,
              hashingService,
              videoAnalysisService,
              sharedConfigurationService,
              fileTypeDetector,
              batchServiceConfiguration.storageConfiguration
            )
          }

          workExecutor = withTransaction("work-executor") {
            new WorkExecutorImpl[F, ConnectionIO](
              DoobieFileResourceDao,
              workerDao,
              DoobieVideoMetadataDao,
              repositoryService,
              batchSchedulingService,
              videoAnalysisService,
              batchVideoService,
              downloadService,
              youtubeVideoDownloader,
              videoEnrichmentService,
              batchServiceConfiguration.storageConfiguration
            )
          }

          instanceId <- Resource.eval(RandomGenerator[F, UUID].generate).map(_.toString)

          scheduler = withTransaction("scheduler") {
            new SchedulerImpl[F, ConnectionIO](
              batchSchedulingService,
              BatchJobMetrics.synchronizationService(metrics, synchronizationService),
              batchVideoService,
              videoWatchHistoryService,
              new MeteredWorkExecutor[F](metrics, workExecutor),
              BatchJobMetrics.duplicateDetectionService(metrics, batchDuplicateDetectionService),
              videoWatchMetricsSubscriber,
              scanForVideosCommandSubscriber,
              passwordResetEmails,
              apiConfigurationService.get(ApiConfigKey.WorkerStatus),
              workerDao,
              DoobieMessageDao,
              pubSubProvider.messageTransaction,
              batchServiceConfiguration.workerConfiguration,
              instanceId
            )
          }
        } yield scheduler
      }
}
