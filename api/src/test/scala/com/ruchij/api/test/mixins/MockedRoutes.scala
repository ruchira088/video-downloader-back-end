package com.ruchij.api.test.mixins

import cats.effect.kernel.Async
import com.ruchij.api.services.asset.AssetService
import com.ruchij.api.services.authentication.AuthenticationService
import com.ruchij.api.services.detection.ApiDuplicateDetectionService
import com.ruchij.api.services.health.HealthService
import com.ruchij.api.services.playlist.PlaylistService
import com.ruchij.api.services.scheduling.ApiSchedulingService
import com.ruchij.api.services.scheduling.models.ScheduledVideoDeletion
import com.ruchij.api.services.user.UserService
import com.ruchij.api.services.video.ApiVideoService
import com.ruchij.api.web.Routes
import com.ruchij.core.daos.scheduling.models.ScheduledVideoDownload
import com.ruchij.core.messaging.Publisher
import com.ruchij.core.messaging.models.HttpMetric
import com.ruchij.core.monitoring.metrics.Metrics
import com.ruchij.core.services.scheduling.models.DownloadProgress
import com.ruchij.core.services.video.{VideoAnalysisService, VideoWatchHistoryService}
import com.ruchij.core.types.Clock
import fs2.Stream
import fs2.compression.Compression
import org.http4s.HttpApp
import org.scalamock.scalatest.MockFactory
import org.scalatest.{OneInstancePerTest, TestSuite}

trait MockedRoutes[F[_]] extends MockFactory with OneInstancePerTest { self: TestSuite =>

  val userService: UserService[F] = mock[UserService[F]]
  val apiVideoService: ApiVideoService[F] = mock[ApiVideoService[F]]
  val playlistService: PlaylistService[F] = mock[PlaylistService[F]]
  val videoAnalysisService: VideoAnalysisService[F] = mock[VideoAnalysisService[F]]
  val apiSchedulingService: ApiSchedulingService[F] = mock[ApiSchedulingService[F]]
  val assetService: AssetService[F] = mock[AssetService[F]]
  val videoWatchHistoryService: VideoWatchHistoryService[F] = mock[VideoWatchHistoryService[F]]
  val healthService: HealthService[F] = mock[HealthService[F]]
  val authenticationService: AuthenticationService[F] = mock[AuthenticationService[F]]
  val downloadProgressStream: Stream[F, DownloadProgress] = Stream.empty
  val scheduledVideoDownloadUpdatesStream: Stream[F, ScheduledVideoDownload] = Stream.empty
  val scheduledVideoDeletionsStream: Stream[F, ScheduledVideoDeletion] = Stream.empty
  val metricPublisher: Publisher[F, HttpMetric] = mock[Publisher[F, HttpMetric]]
  val duplicateDetectionService: ApiDuplicateDetectionService[F] = mock[ApiDuplicateDetectionService[F]]

  val async: Async[F]
  val clock: Clock[F]
  val compression: Compression[F]

  def createRoutes(): HttpApp[F] =
    Routes(
      userService,
      apiVideoService,
      videoAnalysisService,
      apiSchedulingService,
      playlistService,
      assetService,
      videoWatchHistoryService,
      healthService,
      authenticationService,
      downloadProgressStream,
      scheduledVideoDownloadUpdatesStream,
      scheduledVideoDeletionsStream,
      metricPublisher,
      duplicateDetectionService,
      Set.empty,
      Metrics.noOp[F](using async)
    )(using async, clock, compression)

  def ignoreHttpMetrics(): F[Unit] =
    async.delay {
      (metricPublisher.publishOne).expects(*).anyNumberOfTimes().returns(async.unit)
    }
}
