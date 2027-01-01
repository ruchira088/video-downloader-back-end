package com.ruchij.api.web.middleware

import org.http4s.Uri

/** Maps the path of a request to the endpoint that serves it, for use in metrics. Only the endpoints listed here are
  * ever returned: requests reach the metrics before they are authenticated, so using their paths as they are would let
  * anybody create an unlimited number of time series.
  */
object Endpoints {
  val Unmatched = "unmatched"

  // Kept in step with openapi.yaml by EndpointsSpec
  private val All: List[String] =
    List(
      "/favicon.ico",
      "/service/info",
      "/service/health",
      "/authentication/login",
      "/authentication/logout",
      "/authentication/user",
      "/authentication/passkeys/login/options",
      "/authentication/passkeys/login",
      "/authentication/passkeys/registration/options",
      "/authentication/passkeys",
      "/authentication/passkeys/id/{credentialId}",
      "/users",
      "/users/forgot-password",
      "/users/id/{userId}/reset-password",
      "/users/id/{userId}",
      "/videos/search",
      "/videos/summary",
      "/videos/history",
      "/videos/scan",
      "/videos/metadata",
      "/videos/id/{videoId}",
      "/videos/id/{videoId}/metadata",
      "/videos/id/{videoId}/snapshots",
      "/videos/queue-incomplete-downloads",
      "/videos/duplicates",
      "/schedule",
      "/schedule/retry-failed",
      "/schedule/search",
      "/schedule/id/{videoId}",
      "/schedule/updates",
      "/schedule/worker-status",
      "/playlists",
      "/playlists/id/{playlistId}",
      "/playlists/id/{playlistId}/album-art",
      "/assets/thumbnail/id/{id}",
      "/assets/album-art/id/{id}",
      "/assets/snapshot/id/{id}",
      "/assets/video/id/{id}"
    )

  private val Templates: List[(String, List[String])] =
    All.map(endpoint => endpoint -> endpoint.split('/').toList.drop(1))

  def of(path: Uri.Path): String = {
    val segments = path.segments.toList.map(_.decoded())

    Templates
      .collectFirst { case (endpoint, template) if matches(template, segments) => endpoint }
      .getOrElse(Unmatched)
  }

  private def matches(template: List[String], segments: List[String]): Boolean =
    template.sizeCompare(segments) == 0 &&
      template.zip(segments).forall { case (expected, segment) => expected.startsWith("{") || expected == segment }
}
