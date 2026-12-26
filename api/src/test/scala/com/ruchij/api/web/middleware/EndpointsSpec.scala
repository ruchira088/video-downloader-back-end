package com.ruchij.api.web.middleware

import org.http4s.Uri
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

class EndpointsSpec extends AnyFlatSpec with Matchers {
  private def endpoint(path: String): String = Endpoints.of(Uri.unsafeFromString(path).path)

  "Endpoints.of" should "replace the IDs in a path" in {
    endpoint("/videos/id/youtube-abc123") mustBe "/videos/id/{videoId}"
    endpoint("/videos/id/youtube-abc123/snapshots") mustBe "/videos/id/{videoId}/snapshots"
    endpoint("/schedule") mustBe "/schedule"
  }

  it should "group every unknown path together, so that clients cannot create new endpoints" in {
    List("/", "/wp-admin", "/videos/unknown", "/videos/id", "/videos/id/abc/unknown").foreach { path =>
      endpoint(path) mustBe "unmatched"
    }
  }

  it should "know every endpoint in openapi.yaml" in {
    val openApi =
      Iterator
        .iterate(Path.of("").toAbsolutePath)(_.getParent)
        .takeWhile(_ != null)
        .map(_.resolve("openapi.yaml"))
        .find(Files.exists(_))
        .getOrElse(fail("Unable to find openapi.yaml"))

    val documentedPaths =
      Files.readAllLines(openApi).asScala.toList.collect { case s"  /$path:" => s"/$path" }

    documentedPaths must not be empty
    documentedPaths.filter(path => Endpoints.of(Uri.Path.unsafeFromString(path)) != path) mustBe empty
  }
}
