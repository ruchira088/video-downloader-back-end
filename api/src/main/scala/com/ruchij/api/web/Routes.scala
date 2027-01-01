package com.ruchij.api.web

import cats.effect.Async
import com.ruchij.api.daos.user.models.Email
import cats.implicits.*
import com.ruchij.api.services.asset.AssetService
import com.ruchij.api.services.authentication.AuthenticationService
import com.ruchij.api.services.detection.ApiDuplicateDetectionService
import com.ruchij.api.services.health.HealthService
import com.ruchij.api.services.models.Context.RequestContext
import com.ruchij.api.services.passkey.PasskeyService
import com.ruchij.api.services.playlist.PlaylistService
import com.ruchij.api.services.scheduling.ApiSchedulingService
import com.ruchij.api.services.scheduling.models.ScheduledVideoDeletion
import com.ruchij.api.services.user.UserService
import com.ruchij.api.services.video.ApiVideoService
import com.ruchij.api.web.middleware.Authenticator.AuthenticatedRequestContextMiddleware
import com.ruchij.api.web.middleware.*
import com.ruchij.api.web.routes.*
import com.ruchij.core.daos.scheduling.models.ScheduledVideoDownload
import com.ruchij.core.monitoring.metrics.Metrics
import com.ruchij.core.services.scheduling.models.DownloadProgress
import com.ruchij.core.services.video.{VideoAnalysisService, VideoWatchHistoryService}
import com.ruchij.core.types.Clock
import fs2.Stream
import fs2.compression.Compression
import org.http4s.dsl.Http4sDsl
import org.http4s.server.ContextRouter
import org.http4s.server.middleware.GZip
import org.http4s.{ContextRoutes, HttpApp}

object Routes {

  def apply[F[_]: Async: Clock: Compression](
    userService: UserService[F],
    requestReset: Email => F[Unit],
    apiVideoService: ApiVideoService[F],
    videoAnalysisService: VideoAnalysisService[F],
    apiSchedulingService: ApiSchedulingService[F],
    playlistService: PlaylistService[F],
    assetService: AssetService[F],
    videoWatchHistoryService: VideoWatchHistoryService[F],
    healthService: HealthService[F],
    authenticationService: AuthenticationService[F],
    passkeyService: PasskeyService[F],
    downloadProgressStream: Stream[F, DownloadProgress],
    scheduledVideoDownloadUpdatesStream: Stream[F, ScheduledVideoDownload],
    scheduledVideoDeletionsStream: Stream[F, ScheduledVideoDeletion],
    duplicateDetectionService: ApiDuplicateDetectionService[F],
    allowedOrigins: Set[String],
    metrics: Metrics[F]
  ): HttpApp[F] = {
    given dsl: Http4sDsl[F] = new Http4sDsl[F] {}

    val authMiddleware: AuthenticatedRequestContextMiddleware[F] =
      Authenticator.middleware[F](authenticationService, strict = true)

    val contextRoutes: ContextRoutes[RequestContext, F] =
      WebServerRoutes[F] <+>
        ContextRouter[F, RequestContext](
          "/users" -> UserRoutes(userService, authenticationService, requestReset),
          "/authentication" -> AuthenticationRoutes(authenticationService),
          "/authentication/passkeys" -> PasskeyRoutes(passkeyService, authenticationService),
          "/schedule" -> authMiddleware(
            SchedulingRoutes(
              apiSchedulingService,
              downloadProgressStream,
              scheduledVideoDownloadUpdatesStream,
              scheduledVideoDeletionsStream
            )
          ),
          "/videos" -> authMiddleware(
            VideoRoutes(apiVideoService, videoAnalysisService, videoWatchHistoryService, duplicateDetectionService)
          ),
          "/playlists" -> authMiddleware(PlaylistRoutes(playlistService)),
          "/assets" -> authMiddleware(AssetRoutes(assetService)),
          "/service" -> ServiceRoutes(healthService, authenticationService)
        )

    HttpServerMetrics(metrics) {
      GZip {
        Cors[F](allowedOrigins) {
          RequestContextMiddleware {
            SentryMiddleware.captureResponseErrors {
              ExceptionHandler {
                SentryMiddleware {
                  NotFoundHandler { contextRoutes }
                }
              }
            }
          }
        }
      }
    }
  }
}
