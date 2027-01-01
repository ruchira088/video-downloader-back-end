package com.ruchij.api.web.routes

import cats.effect.IO
import cats.implicits.*
import com.ruchij.api.daos.passkey.models.Passkey
import com.ruchij.api.exceptions.{AuthenticationException, AuthorizationException, ResourceConflictException}
import com.ruchij.api.services.authentication.AuthenticationService.{Password, Secret}
import com.ruchij.api.services.authentication.models.AuthenticationToken
import com.ruchij.api.services.passkey.models.CeremonyOptions
import com.ruchij.api.test.data.ApiTestData
import com.ruchij.api.test.matchers.*
import com.ruchij.api.test.mixins.io.MockedRoutesIO
import com.ruchij.core.exceptions.{ResourceNotFoundException, ValidationException}
import com.ruchij.core.test.IOSupport.runIO
import com.ruchij.core.types.TimeUtils
import io.circe.Json
import io.circe.literal.*
import org.http4s.circe.CirceEntityEncoder.*
import org.http4s.client.dsl.io.*
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import org.http4s.{Request, RequestCookie, Response, Status}
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers

class PasskeyRoutesSpec extends AnyFlatSpec with Matchers with MockedRoutesIO {
  private val timestamp = TimeUtils.instantOf(2022, 8, 1, 10, 10)
  private val user = ApiTestData.NormalUser
  private val secret = Secret("test-secret-uuid")

  private val token =
    AuthenticationToken(user.id, secret, timestamp.plus(java.time.Duration.ofDays(45)), timestamp, 0, timestamp)

  private val passkey =
    Passkey("credential-id", user.id, "public-key", 7, true, true, List("internal"), "Laptop", timestamp, None)

  private val passkeyJson =
    json"""{ "id": "credential-id", "name": "Laptop", "createdAt": "2022-08-01T10:10:00Z", "lastUsedAt": null }"""

  private val credential = json"""{ "id": "credential-id", "type": "public-key" }"""
  private val ceremonyOptions = CeremonyOptions("ceremony-id", json"""{ "challenge": "abc" }""")
  private val ceremonyOptionsJson = json"""{ "ceremonyId": "ceremony-id", "options": { "challenge": "abc" } }"""

  private def run(request: Request[IO]): IO[Response[IO]] = createRoutes().run(request)

  private def runSignedIn(request: Request[IO]): IO[Response[IO]] = {
    (authenticationService.authenticate).expects(secret).returns(IO.pure((token, user)))
    run(request.addCookie(RequestCookie("authentication", secret.value)))
  }

  private def authenticationCookie(response: Response[IO]): Option[String] =
    response.cookies.find(_.name == "authentication").map(_.content)

  private def mustKeepTheSession(response: Response[IO]): Assertion =
    authenticationCookie(response).forall(_.nonEmpty) mustBe true

  "POST /authentication/passkeys/login/options" should "return the options without a session" in runIO {
    (() => passkeyService.startLogin).expects().returns(IO.pure(ceremonyOptions))

    run(Request[IO](POST, uri"/authentication/passkeys/login/options")).map { response =>
      response must haveStatus(Status.Ok)
      response must haveJson(ceremonyOptionsJson)
    }
  }

  "POST /authentication/passkeys/login" should "return the token and set the cookie" in runIO {
    (passkeyService.finishLogin).expects("ceremony-id", credential).returns(IO.pure(token))

    run(POST(json"""{ "ceremonyId": "ceremony-id", "credential": $credential }""", uri"/authentication/passkeys/login"))
      .map { response =>
        response must haveStatus(Status.Created)
        response must haveJson {
          json"""{
            "userId": ${user.id},
            "secret": "test-secret-uuid",
            "expiresAt": "2022-09-15T10:10:00Z",
            "issuedAt": "2022-08-01T10:10:00Z",
            "renewals": 0
          }"""
        }
        authenticationCookie(response) mustBe Some(secret.value)
      }
  }

  it should "be unauthorized when the passkey is rejected" in runIO {
    (passkeyService.finishLogin)
      .expects("ceremony-id", credential)
      .returns(IO.raiseError(AuthenticationException("Unable to sign in with this passkey")))

    run(POST(json"""{ "ceremonyId": "ceremony-id", "credential": $credential }""", uri"/authentication/passkeys/login"))
      .map { response =>
        response must haveStatus(Status.Unauthorized)
        response must haveJson(json"""{ "errorMessages": [ "Unable to sign in with this passkey" ] }""")
      }
  }

  it should "reject a request without a credential" in runIO {
    run(POST(json"""{ "ceremonyId": "ceremony-id" }""", uri"/authentication/passkeys/login"))
      .map(_ must haveStatus(Status.BadRequest))
  }

  "POST /authentication/passkeys/registration/options" should "return the options to a recent session" in runIO {
    (passkeyService.startRegistration).expects(user, secret, None).returns(IO.pure(ceremonyOptions))

    runSignedIn(POST(Json.obj(), uri"/authentication/passkeys/registration/options")).map { response =>
      response must haveStatus(Status.Ok)
      response must haveJson(ceremonyOptionsJson)
    }
  }

  it should "pass on the password" in runIO {
    (passkeyService.startRegistration)
      .expects(user, secret, Some(Password("my-password")))
      .returns(IO.pure(ceremonyOptions))

    runSignedIn(POST(json"""{ "password": "my-password" }""", uri"/authentication/passkeys/registration/options"))
      .map(_ must haveStatus(Status.Ok))
  }

  it should "keep the session when the password is needed" in runIO {
    (passkeyService.startRegistration)
      .expects(user, secret, None)
      .returns(IO.raiseError(AuthorizationException("Enter your password to add a passkey")))

    runSignedIn(POST(Json.obj(), uri"/authentication/passkeys/registration/options")).map { response =>
      response must haveStatus(Status.Forbidden)
      response must haveJson(json"""{ "errorMessages": [ "Enter your password to add a passkey" ] }""")
      mustKeepTheSession(response)
    }
  }

  it should "keep the session when the password is wrong" in runIO {
    (passkeyService.startRegistration)
      .expects(user, secret, Some(Password("typo")))
      .returns(IO.raiseError(ValidationException("Incorrect password")))

    runSignedIn(POST(json"""{ "password": "typo" }""", uri"/authentication/passkeys/registration/options")).map {
      response =>
        response must haveStatus(Status.BadRequest)
        response must haveJson(json"""{ "errorMessages": [ "Incorrect password" ] }""")
        mustKeepTheSession(response)
    }
  }

  private val registration =
    json"""{ "ceremonyId": "ceremony-id", "name": "Laptop", "credential": $credential }"""

  "POST /authentication/passkeys" should "add the passkey, without returning its key" in runIO {
    (passkeyService.finishRegistration)
      .expects(user, "ceremony-id", "Laptop", credential)
      .returns(IO.pure(passkey))

    runSignedIn(POST(registration, uri"/authentication/passkeys")).map { response =>
      response must haveStatus(Status.Created)
      response must haveJson(passkeyJson)
    }
  }

  it should "be a conflict when the passkey was already added" in runIO {
    (passkeyService.finishRegistration)
      .expects(user, "ceremony-id", "Laptop", credential)
      .returns(IO.raiseError(ResourceConflictException("This passkey has already been added")))

    runSignedIn(POST(registration, uri"/authentication/passkeys")).map(_ must haveStatus(Status.Conflict))
  }

  "GET /authentication/passkeys" should "list the user's passkeys" in runIO {
    (passkeyService.findByUser)
      .expects(user)
      .returns(IO.pure(List(passkey, passkey.copy(credentialId = "other-id", lastUsedAt = Some(timestamp)))))

    runSignedIn(GET(uri"/authentication/passkeys")).map { response =>
      response must haveStatus(Status.Ok)
      response must haveJson {
        json"""{
          "results": [
            $passkeyJson,
            {
              "id": "other-id",
              "name": "Laptop",
              "createdAt": "2022-08-01T10:10:00Z",
              "lastUsedAt": "2022-08-01T10:10:00Z"
            }
          ]
        }"""
      }
    }
  }

  "PUT /authentication/passkeys/id/{credentialId}" should "rename the passkey" in runIO {
    (passkeyService.rename).expects(user, "credential-id", "Laptop").returns(IO.pure(passkey))

    runSignedIn(PUT(json"""{ "name": "Laptop" }""", uri"/authentication/passkeys/id/credential-id")).map { response =>
      response must haveStatus(Status.Ok)
      response must haveJson(passkeyJson)
    }
  }

  "DELETE /authentication/passkeys/id/{credentialId}" should "remove the passkey" in runIO {
    (passkeyService.delete).expects(user, "credential-id").returns(IO.pure(passkey))

    runSignedIn(DELETE(uri"/authentication/passkeys/id/credential-id")).map { response =>
      response must haveStatus(Status.Ok)
      response must haveJson(passkeyJson)
    }
  }

  it should "not find a passkey that the user does not have" in runIO {
    (passkeyService.delete)
      .expects(user, "credential-id")
      .returns(IO.raiseError(ResourceNotFoundException("Passkey not found")))

    runSignedIn(DELETE(uri"/authentication/passkeys/id/credential-id")).map(_ must haveStatus(Status.NotFound))
  }

  "Adding and managing passkeys" should "need a session" in runIO {
    List(
      POST(Json.obj(), uri"/authentication/passkeys/registration/options"),
      POST(registration, uri"/authentication/passkeys"),
      GET(uri"/authentication/passkeys"),
      PUT(json"""{ "name": "Laptop" }""", uri"/authentication/passkeys/id/credential-id"),
      DELETE(uri"/authentication/passkeys/id/credential-id")
    ).traverse(request => run(request).map(_.status)).map(_ mustBe List.fill(5)(Status.Unauthorized))
  }
}
