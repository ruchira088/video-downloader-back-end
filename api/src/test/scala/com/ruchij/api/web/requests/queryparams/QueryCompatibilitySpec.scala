package com.ruchij.api.web.requests.queryparams

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers
import SingleValueQueryParameter.*

class QueryCompatibilitySpec extends AnyFlatSpec with Matchers {
  "Legacy OpenAPI query parameters" should "enable file deletion" in {
    DeleteVideoFileQueryParameter.unapply(Map("deleteVideoFile" -> List("true"))) mustBe Some(true)
  }

  it should "set the requested page" in {
    PageNumberQueryParameter.unapply(Map("pageNumber" -> List("3"))) mustBe Some(3)
  }

  it should "apply the search term" in {
    SearchTermQueryParameter.unapply(Map("term" -> List("travel"))) mustBe Some(Some("travel"))
  }

  it should "accept ascending order" in {
    OrderQueryParameter.unapply(Map("order" -> List("ascending"))) mustBe Some(
      com.ruchij.core.services.models.Order.Ascending
    )
  }

  it should "prefer canonical arguments and keep the default page size" in {
    DeleteVideoFileQueryParameter.unapply(
      Map("delete-video-file" -> List("false"), "deleteVideoFile" -> List("true"))
    ) mustBe Some(false)
    PageSizeQueryParameter.unapply(Map.empty) mustBe Some(25)
    PageSizeQueryParameter.unapply(Map("pageSize" -> List("4"))) mustBe Some(4)
    SearchTermQueryParameter.unapply(Map("searchTerm" -> List("term"))) mustBe Some(Some("term"))
    SearchQuery
      .fromQueryParameters[Either[Throwable, *]]
      .run(Map("sortBy" -> List("size")))
      .toOption
      .flatMap(_.pagingAndSortingQuery.maybeSortBy) mustBe Some(com.ruchij.core.services.models.SortBy.Size)
  }
}
