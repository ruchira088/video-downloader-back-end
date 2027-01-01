package com.ruchij.api.services.passkey.models

import cats.{Applicative, MonadThrow}
import com.ruchij.core.kv.codecs.{KVDecoder, KVEncoder}
import com.ruchij.core.kv.keys.{KVStoreKey, KeySpace, KeySpacedKeyEncoder}
import io.circe.generic.semiauto.deriveCodec
import io.circe.parser.decode
import io.circe.syntax.EncoderOps
import io.circe.{Codec, Json}

import scala.concurrent.duration.{DurationInt, FiniteDuration}

/** What the browser needs to create or use a passkey. The options are in the JSON format that
  * `PublicKeyCredential.parseCreationOptionsFromJSON` and `parseRequestOptionsFromJSON` read.
  */
final case class CeremonyOptions(ceremonyId: String, options: Json)

/** The requests that are waiting for the browser's response. They are stored as JSON rather than as products of their
  * fields, since the request contains the user's name, which could contain the key-value store's field separator.
  */
object PasskeyCeremony {
  private val Ttl: FiniteDuration = 10.minutes

  final case class LoginCeremonyKey(ceremonyId: String) extends KVStoreKey

  final case class LoginCeremony(request: String)

  final case class RegistrationCeremonyKey(ceremonyId: String) extends KVStoreKey

  final case class RegistrationCeremony(userId: String, request: String)

  given LoginCeremonyKeySpace: KeySpace[LoginCeremonyKey, LoginCeremony] {
    override val name: String = "passkey-login"

    override val maybeTtl: Option[FiniteDuration] = Some(Ttl)
  }

  given RegistrationCeremonyKeySpace: KeySpace[RegistrationCeremonyKey, RegistrationCeremony] {
    override val name: String = "passkey-registration"

    override val maybeTtl: Option[FiniteDuration] = Some(Ttl)
  }

  given loginCeremonyKeyEncoder[F[_]: Applicative]: KeySpacedKeyEncoder[F, LoginCeremonyKey] =
    KeySpacedKeyEncoder.of(LoginCeremonyKeySpace, KVEncoder[F, String].coMap[LoginCeremonyKey](_.ceremonyId))

  given registrationCeremonyKeyEncoder[F[_]: Applicative]: KeySpacedKeyEncoder[F, RegistrationCeremonyKey] =
    KeySpacedKeyEncoder.of(
      RegistrationCeremonyKeySpace,
      KVEncoder[F, String].coMap[RegistrationCeremonyKey](_.ceremonyId)
    )

  private given loginCeremonyCodec: Codec[LoginCeremony] = deriveCodec

  private given registrationCeremonyCodec: Codec[RegistrationCeremony] = deriveCodec

  given loginCeremonyKVEncoder[F[_]: Applicative]: KVEncoder[F, LoginCeremony] = jsonEncoder

  given loginCeremonyKVDecoder[F[_]: MonadThrow]: KVDecoder[F, LoginCeremony] = jsonDecoder

  given registrationCeremonyKVEncoder[F[_]: Applicative]: KVEncoder[F, RegistrationCeremony] = jsonEncoder

  given registrationCeremonyKVDecoder[F[_]: MonadThrow]: KVDecoder[F, RegistrationCeremony] = jsonDecoder

  private def jsonEncoder[F[_]: Applicative, A: Codec]: KVEncoder[F, A] =
    KVEncoder[F, String].coMap[A](_.asJson.noSpaces)

  private def jsonDecoder[F[_]: MonadThrow, A: Codec]: KVDecoder[F, A] =
    KVDecoder[F, String].mapF(value => MonadThrow[F].fromEither(decode[A](value)))
}
