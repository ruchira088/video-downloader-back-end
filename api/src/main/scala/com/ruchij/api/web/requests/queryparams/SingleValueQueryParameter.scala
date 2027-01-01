package com.ruchij.api.web.requests.queryparams

import cats.ApplicativeThrow
import cats.syntax.functor.*
import cats.data.Kleisli
import com.ruchij.api.web.requests.queryparams.QueryParameter.{given, *}
import com.ruchij.core.daos.scheduling.models.RangeValue
import com.ruchij.core.services.models.Order
import org.http4s.QueryParamDecoder

import scala.concurrent.duration.FiniteDuration

abstract class SingleValueQueryParameter[A: QueryParamDecoder](key: String, defaultValue: A) extends QueryParameter[A] {
  override def parse[F[_]: ApplicativeThrow]: Kleisli[F, QueryParameters, A] =
    Kleisli { params =>
      // Prefer the canonical spelling when an older OpenAPI client sends both.
      val keys = key :: SingleValueQueryParameter.aliases.getOrElse(key, Nil)
      val selected = keys.find(params.contains).getOrElse(key)
      QueryParameter.parse[F, A](selected).run(params).map(_.headOption.getOrElse(defaultValue))
    }
}

object SingleValueQueryParameter {
  private val aliases = Map(
    "page-number" -> List("pageNumber"),
    "page-size" -> List("pageSize"),
    "sort-by" -> List("sortBy"),
    "search-term" -> List("term", "searchTerm"),
    "delete-video-file" -> List("deleteVideoFile")
  )

  private given QueryParamDecoder[Order] = QueryParamDecoder[String].emap { value =>
    Order.values
      .find(order => order.entryName.equalsIgnoreCase(value) || order.toString.equalsIgnoreCase(value))
      .toRight(org.http4s.ParseFailure("Invalid order", "Expected asc or desc"))
  }

  case object PageNumberQueryParameter extends SingleValueQueryParameter(key = "page-number", defaultValue = 0)

  case object PageSizeQueryParameter extends SingleValueQueryParameter(key = "page-size", defaultValue = 25)

  case object DurationRangeQueryParameter
      extends SingleValueQueryParameter[RangeValue[FiniteDuration]](
        key = "duration",
        defaultValue = RangeValue.all[FiniteDuration]
      )

  case object SizeRangeQueryParameter
      extends SingleValueQueryParameter[RangeValue[Long]](key = "size", defaultValue = RangeValue.all[Long])

  case object SearchTermQueryParameter
      extends SingleValueQueryParameter[Option[String]](key = "search-term", defaultValue = None)

  case object OrderQueryParameter extends SingleValueQueryParameter[Order]("order", defaultValue = Order.Descending)

  case object DeleteVideoFileQueryParameter
      extends SingleValueQueryParameter[Boolean]("delete-video-file", defaultValue = false)
}
