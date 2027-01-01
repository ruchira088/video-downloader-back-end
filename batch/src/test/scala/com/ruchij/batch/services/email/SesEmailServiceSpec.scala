package com.ruchij.batch.services.email

import cats.effect.{IO, Ref}
import com.comcast.ip4s.{ipv4, port}
import com.ruchij.batch.config.EmailConfiguration
import com.ruchij.core.test.IOSupport.runIO
import io.circe.parser.parse
import org.http4s.{HttpApp, Method, Response, Status}
import org.http4s.ember.server.EmberServerBuilder
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.must.Matchers
import org.typelevel.ci.CIStringSyntax
import software.amazon.awssdk.auth.credentials.{AwsBasicCredentials, StaticCredentialsProvider}
import software.amazon.awssdk.services.sesv2.SesV2AsyncClient

import java.net.URI

class SesEmailServiceSpec extends AnyFlatSpec with Matchers {
  private val config = EmailConfiguration(
    provider = "ses",
    sender = "sender@example.org",
    resetUrl = "https://api.example.org/users/reset-password",
    sesRegion = "ap-southeast-2"
  )
  private case class Call(method: Method, path: String, authorization: String, body: String)

  private def send(status: Status): IO[(Either[Throwable, Unit], List[Call])] =
    Ref.of[IO, List[Call]](Nil).flatMap { calls =>
      val app = HttpApp[IO] { request =>
        request.as[String].flatMap { body =>
          val auth = request.headers.get(ci"Authorization").fold("")(_.head.value)
          val response = if (status.isSuccess) """{"MessageId":"sent"}""" else """{"message":"Unavailable"}"""
          calls
            .update(_ :+ Call(request.method, request.uri.path.renderString, auth, body))
            .as(Response[IO](status).withEntity(response))
        }
      }

      EmberServerBuilder.default[IO].withHost(ipv4"127.0.0.1").withPort(port"0").withHttpApp(app).build.use { server =>
        val credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"))
        SesEmailService
          .create[IO](
            config,
            SesV2AsyncClient
              .builder()
              .credentialsProvider(credentials)
              .endpointOverride(URI.create(s"http://127.0.0.1:${server.address.getPort}"))
          )
          .use { mail =>
            mail
              .send("recipient@example.org", "Reset password", EmailBody("Here’s your link", "<p>Here’s your link</p>"))
              .attempt
              .flatMap(result => calls.get.map(result -> _))
          }
      }
    }

  "SES delivery" should "send a signed UTF-8 SendEmail request for one recipient" in runIO {
    send(Status.Ok).map { case (result, calls) =>
      result mustBe Right(())
      calls.size mustBe 1
      val call = calls.head
      call.method mustBe Method.POST
      call.path mustBe "/v2/email/outbound-emails"
      call.authorization must include("/ap-southeast-2/ses/aws4_request")
      val json = parse(call.body).fold(throw _, identity).hcursor
      json.get[String]("FromEmailAddress") mustBe Right(config.sender)
      json.downField("Destination").get[List[String]]("ToAddresses") mustBe Right(List("recipient@example.org"))
      val simple = json.downField("Content").downField("Simple")
      simple.downField("Subject").get[String]("Data") mustBe Right("Reset password")
      val html = simple.downField("Body").downField("Html")
      html.get[String]("Charset") mustBe Right("UTF-8")
      html.get[String]("Data") mustBe Right("<p>Here’s your link</p>")
      val text = simple.downField("Body").downField("Text")
      text.get[String]("Charset") mustBe Right("UTF-8")
      text.get[String]("Data") mustBe Right("Here’s your link")
    }
  }

  it should "return a service failure to the worker without retrying inside the SDK" in runIO {
    send(Status.ServiceUnavailable).map { case (result, calls) =>
      result.isLeft mustBe true
      calls.size mustBe 1
    }
  }
}
