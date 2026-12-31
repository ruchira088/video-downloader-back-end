package com.ruchij.api.web.routes

import cats.effect.Async
import com.ruchij.api.daos.user.models.Email
import org.http4s.StaticFile
import cats.implicits.*
import com.ruchij.api.circe.ValueClassCodecs.given
import com.ruchij.api.services.authentication.AuthenticationService
import com.ruchij.api.services.models.Context.{AuthenticatedRequestContext, RequestContext}
import com.ruchij.api.services.user.UserService
import com.ruchij.api.web.middleware.Authenticator
import com.ruchij.api.web.requests.{CreateUserRequest, ForgotPasswordRequest, ResetPasswordRequest}
import com.ruchij.api.web.requests.RequestOps.to
import com.ruchij.api.web.responses.ResultResponse
import com.ruchij.core.circe.Encoders.given
import io.circe.generic.auto.*
import org.http4s.ContextRoutes
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl

object UserRoutes {
  def apply[F[_]: Async](
    userService: UserService[F],
    authenticationService: AuthenticationService[F],
    requestReset: Email => F[Unit]
  )(using dsl: Http4sDsl[F]): ContextRoutes[RequestContext, F] = {
    import dsl.*

    val unauthenticatedRoutes =
      ContextRoutes.of[RequestContext, F] {
        case contextRequest @ POST -> Root as _ =>
          for {
            CreateUserRequest(firstName, lastName, email, password) <- contextRequest.to[CreateUserRequest]
            user <- userService.create(firstName, lastName, email, password)
            response <- Created(user)
          } yield response

        case GET -> Root / "reset-password" as _ =>
          StaticFile.fromResource[F]("reset-password.html").getOrElseF(NotFound())

        case contextRequest @ PUT -> Root / "forgot-password" as _ =>
          for {
            ForgotPasswordRequest(email) <- contextRequest.to[ForgotPasswordRequest]
            result <- requestReset(email).attempt
            response <-
              if (result.isRight) Ok(ResultResponse("If the account exists, a password reset link will be emailed."))
              else ServiceUnavailable(ResultResponse("Please try again later."))
          } yield response

        case contextRequest @ PUT -> Root / "id" / userId / "reset-password" as _ =>
          for {
            ResetPasswordRequest(token, password) <- contextRequest.to[ResetPasswordRequest]
            user <- userService.resetPassword(userId, token, password)
            response <- Ok(user)
          } yield response
      }

    val authenticatedRoutes =
      ContextRoutes.of[AuthenticatedRequestContext, F] {
        case DELETE -> Root / "id" / userId as AuthenticatedRequestContext(adminUser, _) =>
          userService
            .delete(userId, adminUser)
            .flatMap(user => Ok(user))
      }

    unauthenticatedRoutes <+>
      Authenticator.middleware[F](authenticationService, strict = true).apply(authenticatedRoutes)
  }
}
