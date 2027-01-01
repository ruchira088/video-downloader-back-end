package com.ruchij.api.web.routes

import cats.ApplicativeThrow
import cats.effect.Async
import cats.implicits.*
import com.ruchij.api.circe.ValueClassCodecs.given
import com.ruchij.api.exceptions.AuthenticationException
import com.ruchij.api.services.authentication.AuthenticationService
import com.ruchij.api.services.models.Context.{AuthenticatedRequestContext, RequestContext}
import com.ruchij.api.services.passkey.PasskeyService
import com.ruchij.api.web.middleware.Authenticator
import com.ruchij.api.web.requests.RequestOps.to
import com.ruchij.api.web.requests.{
  PasskeyLoginRequest,
  PasskeyRegistrationOptionsRequest,
  PasskeyRegistrationRequest,
  UpdatePasskeyRequest
}
import com.ruchij.api.web.responses.{AuthenticationTokenResponse, IterableResponse, PasskeyResponse}
import com.ruchij.core.circe.Encoders.given
import io.circe.generic.auto.*
import org.http4s.ContextRoutes
import org.http4s.circe.CirceEntityDecoder.circeEntityDecoder
import org.http4s.circe.CirceEntityEncoder.circeEntityEncoder
import org.http4s.dsl.Http4sDsl

object PasskeyRoutes {
  def apply[F[_]: Async](passkeyService: PasskeyService[F], authenticationService: AuthenticationService[F])(using
    dsl: Http4sDsl[F]
  ): ContextRoutes[RequestContext, F] = {
    import dsl.*

    val unauthenticatedRoutes =
      ContextRoutes.of[RequestContext, F] {
        case POST -> Root / "login" / "options" as _ =>
          passkeyService.startLogin.flatMap(ceremonyOptions => Ok(ceremonyOptions))

        case contextRequest @ POST -> Root / "login" as _ =>
          for {
            PasskeyLoginRequest(ceremonyId, credential) <- contextRequest.to[PasskeyLoginRequest]
            authenticationToken <- passkeyService.finishLogin(ceremonyId, credential)
            response <- Created(AuthenticationTokenResponse.from(authenticationToken))
              .flatMap(Authenticator.addCookie[F](authenticationToken, _))
          } yield response
      }

    val authenticatedRoutes =
      ContextRoutes.of[AuthenticatedRequestContext, F] {
        case contextRequest @ POST -> Root / "registration" / "options" as AuthenticatedRequestContext(user, _) =>
          for {
            secret <- ApplicativeThrow[F].fromOption(
              Authenticator.authenticationSecret(contextRequest.req),
              AuthenticationException.MissingAuthenticationToken
            )
            PasskeyRegistrationOptionsRequest(maybePassword) <- contextRequest.to[PasskeyRegistrationOptionsRequest]
            ceremonyOptions <- passkeyService.startRegistration(user, secret, maybePassword)
            response <- Ok(ceremonyOptions)
          } yield response

        case contextRequest @ POST -> Root as AuthenticatedRequestContext(user, _) =>
          for {
            PasskeyRegistrationRequest(ceremonyId, name, credential) <- contextRequest.to[PasskeyRegistrationRequest]
            passkey <- passkeyService.finishRegistration(user, ceremonyId, name, credential)
            response <- Created(PasskeyResponse.from(passkey))
          } yield response

        case GET -> Root as AuthenticatedRequestContext(user, _) =>
          passkeyService
            .findByUser(user)
            .flatMap(passkeys => Ok(IterableResponse(passkeys.map(PasskeyResponse.from))))

        case contextRequest @ PUT -> Root / "id" / credentialId as AuthenticatedRequestContext(user, _) =>
          for {
            UpdatePasskeyRequest(name) <- contextRequest.to[UpdatePasskeyRequest]
            passkey <- passkeyService.rename(user, credentialId, name)
            response <- Ok(PasskeyResponse.from(passkey))
          } yield response

        case DELETE -> Root / "id" / credentialId as AuthenticatedRequestContext(user, _) =>
          passkeyService.delete(user, credentialId).flatMap(passkey => Ok(PasskeyResponse.from(passkey)))
      }

    unauthenticatedRoutes <+>
      Authenticator.middleware[F](authenticationService, strict = true).apply(authenticatedRoutes)
  }
}
