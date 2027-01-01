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

  private lazy val contract = {
    val openApi =
      Iterator
        .iterate(Path.of("").toAbsolutePath)(_.getParent)
        .takeWhile(_ != null)
        .map(_.resolve("openapi.yaml"))
        .find(Files.exists(_))
        .getOrElse(fail("Unable to find openapi.yaml"))

    Files.readAllLines(openApi).asScala.toList
  }

  it should "document the supported query names and paging defaults" in {
    val parameters = contract
      .sliding(2)
      .collect { case List(s"        - name: $name", "          in: query") =>
        name
      }
      .toSet
    parameters must contain allOf ("search-term", "page-number", "page-size", "sort-by", "delete-video-file")
    parameters.intersect(Set("term", "searchTerm", "pageNumber", "pageSize", "sortBy", "deleteVideoFile")) mustBe empty
    val defaults = contract
      .sliding(5)
      .collect { case List("        - name: page-size", _, _, _, default) =>
        default.trim
      }
      .toList
    defaults.distinct mustBe List("default: 25")
  }

  it should "know every endpoint in openapi.yaml" in {
    val documentedPaths =
      contract.collect { case s"  /$path:" => s"/$path" }

    documentedPaths must not be empty
    documentedPaths.filter(path => Endpoints.of(Uri.Path.unsafeFromString(path)) != path) mustBe empty
  }
}
