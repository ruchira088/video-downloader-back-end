package com.ruchij.api.services.passkey

import cats.data.OptionT
import cats.effect.kernel.Sync
import cats.implicits.*
import cats.{Applicative, ApplicativeThrow, MonadThrow, ~>}
import com.ruchij.api.daos.credentials.CredentialsDao
import com.ruchij.api.daos.passkey.PasskeyDao
import com.ruchij.api.daos.passkey.models.Passkey
import com.ruchij.api.daos.user.UserDao
import com.ruchij.api.daos.user.models.User
import com.ruchij.api.exceptions.{AuthenticationException, AuthorizationException, ResourceConflictException}
import com.ruchij.api.services.authentication.AuthenticationService.{Password, Secret}
import com.ruchij.api.services.authentication.SessionIssuer
import com.ruchij.api.services.authentication.models.AuthenticationToken
import com.ruchij.api.services.authentication.models.AuthenticationToken.AuthenticationTokenKey
import com.ruchij.api.services.hashing.PasswordHashingService
import com.ruchij.api.services.passkey.PasskeyServiceImpl.*
import com.ruchij.api.services.passkey.models.CeremonyOptions
import com.ruchij.api.services.passkey.models.PasskeyCeremony.*
import com.ruchij.api.services.user.UserServiceImpl.UniqueViolationSqlState
import com.ruchij.core.daos.doobie.DoobieUtils.one
import com.ruchij.core.exceptions.{ResourceNotFoundException, ValidationException}
import com.ruchij.core.kv.KeySpacedKeyValueStore
import com.ruchij.core.logging.Logger
import com.ruchij.core.types.{Clock, RandomGenerator}
import com.yubico.webauthn.data.{
  AttestationConveyancePreference,
  AuthenticatorResponse,
  AuthenticatorSelectionCriteria,
  PublicKeyCredential,
  PublicKeyCredentialCreationOptions,
  RelyingPartyIdentity,
  ResidentKeyRequirement,
  UserIdentity,
  UserVerificationRequirement
}
import com.yubico.webauthn.{
  AssertionRequest,
  FinishAssertionOptions,
  FinishRegistrationOptions,
  RelyingParty,
  StartAssertionOptions,
  StartRegistrationOptions
}
import io.circe.Json
import io.circe.parser.parse

import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import scala.annotation.nowarn
import scala.jdk.CollectionConverters.*

class PasskeyServiceImpl[F[_]: Sync: Clock: RandomGenerator.Of[UUID], G[_]: MonadThrow](
  authenticationKeyStore: KeySpacedKeyValueStore[F, AuthenticationTokenKey, AuthenticationToken],
  loginCeremonyStore: KeySpacedKeyValueStore[F, LoginCeremonyKey, LoginCeremony],
  registrationCeremonyStore: KeySpacedKeyValueStore[F, RegistrationCeremonyKey, RegistrationCeremony],
  passwordHashingService: PasswordHashingService[F],
  userDao: UserDao[G],
  credentialsDao: CredentialsDao[G],
  passkeyDao: PasskeyDao[G],
  sessionIssuer: SessionIssuer[F],
  relyingPartyId: String,
  origins: Set[String]
)(using transaction: G ~> F)
    extends PasskeyService[F] {
  private val logger = Logger[PasskeyServiceImpl[F, G]]

  override val startLogin: F[CeremonyOptions] =
    for {
      request <- Sync[F].delay {
        relyingParty(Nil, Nil).startAssertion {
          StartAssertionOptions.builder().userVerification(UserVerificationRequirement.REQUIRED).build()
        }
      }
      ceremonyId <- newCeremonyId
      _ <- loginCeremonyStore.put(LoginCeremonyKey(ceremonyId), LoginCeremony(request.toJson))
      options <- browserOptions(request.toCredentialsGetJson)
    } yield CeremonyOptions(ceremonyId, options)

  override def finishLogin(ceremonyId: String, credential: Json): F[AuthenticationToken] =
    for {
      // Taken before anything is checked, so each ceremony allows a single attempt
      ceremony <- OptionT(loginCeremonyStore.take(LoginCeremonyKey(ceremonyId)))
        .getOrElseF(rejectLogin("Unknown, expired or used ceremony"))
      request <- Sync[F].delay(AssertionRequest.fromJson(ceremony.request))
      response <- parseResponse(PublicKeyCredential.parseAssertionResponseJson(credential.noSpaces))(rejectLogin)
      credentialId = response.getId.getBase64Url

      (passkey, user, credentials) <- OptionT {
        transaction {
          OptionT(passkeyDao.findByCredentialId(credentialId)).flatMap { passkey =>
            (OptionT(userDao.findById(passkey.userId)), OptionT(credentialsDao.findCredentialsByUserId(passkey.userId)))
              .mapN((passkey, _, _))
          }.value
        }
      }.getOrElseF(rejectLogin("Unknown passkey"))

      result <- Sync[F]
        .delay {
          relyingParty(List(user), List(passkey)).finishAssertion {
            FinishAssertionOptions.builder().request(request).response(response).build()
          }
        }
        // Also fails with other exceptions, e.g. for a malformed signature. No query runs here, so none of them is ours
        .handleErrorWith(throwable => rejectLogin(throwable.getMessage))
      _ <- if (result.isSuccess) Applicative[F].unit else rejectLogin("The assertion was not successful")

      timestamp <- Clock[F].timestamp
      updated <- transaction {
        passkeyDao.recordUse(
          credentialId,
          result.getSignatureCount,
          backupFlags(response.getResponse).backedUp,
          timestamp
        )
      }
      _ <- if (updated == 1) Applicative[F].unit else rejectLogin("The passkey was removed while signing in")

      authenticationToken <- sessionIssuer.issue(credentials)
    } yield authenticationToken

  override def startRegistration(user: User, secret: Secret, maybePassword: Option[Password]): F[CeremonyOptions] =
    for {
      _ <- confirmIdentity(user, secret, maybePassword)
      userHandle = PasskeyCredentialRepository.userHandle(user.id)
      _ <-
        if (userHandle.size <= MaxUserHandleBytes) Applicative[F].unit
        else invalid("Passkeys are not available for this account")

      passkeys <- findByUser(user)
      request <- Sync[F].delay {
        relyingParty(List(user), passkeys).startRegistration {
          StartRegistrationOptions
            .builder()
            .user {
              UserIdentity
                .builder()
                .name(user.email.value)
                .displayName(s"${user.firstName} ${user.lastName}")
                .id(userHandle)
                .build()
            }
            .authenticatorSelection {
              AuthenticatorSelectionCriteria
                .builder()
                .residentKey(ResidentKeyRequirement.REQUIRED)
                .userVerification(UserVerificationRequirement.REQUIRED)
                .build()
            }
            .build()
        }
      }
      ceremonyId <- newCeremonyId
      _ <- registrationCeremonyStore
        .put(RegistrationCeremonyKey(ceremonyId), RegistrationCeremony(user.id, request.toJson))
      options <- browserOptions(request.toCredentialsCreateJson)
    } yield CeremonyOptions(ceremonyId, options)

  override def finishRegistration(user: User, ceremonyId: String, name: String, credential: Json): F[Passkey] =
    for {
      validName <- validateName(name)
      ceremony <- OptionT(registrationCeremonyStore.take(RegistrationCeremonyKey(ceremonyId)))
        .filter(_.userId == user.id)
        .getOrElseF(invalid("This request has expired. Try again."))
      request <- Sync[F].delay(PublicKeyCredentialCreationOptions.fromJson(ceremony.request))
      response <-
        parseResponse(PublicKeyCredential.parseRegistrationResponseJson(credential.noSpaces))(rejectRegistration)
      credentialId = response.getId.getBase64Url

      existing <- transaction(passkeyDao.findByCredentialId(credentialId))
      _ <- existing.traverse_(_ => ApplicativeThrow[F].raiseError[Unit](AlreadyAdded))

      result <- Sync[F]
        .delay {
          relyingParty(List(user), Nil).finishRegistration {
            FinishRegistrationOptions.builder().request(request).response(response).build()
          }
        }
        .handleErrorWith(throwable => rejectRegistration(throwable.getMessage))

      flags = backupFlags(response.getResponse)
      timestamp <- Clock[F].timestamp
      passkey = Passkey(
        credentialId,
        user.id,
        result.getPublicKeyCose.getBase64Url,
        result.getSignatureCount,
        flags.eligible,
        flags.backedUp,
        response.getResponse.getTransports.asScala.map(_.getId).toList,
        validName,
        timestamp,
        None
      )
      _ <- transaction(passkeyDao.insert(passkey).one).adaptError {
        // The same credential was added at the same time, which the check above cannot see
        case sqlException: SQLException if sqlException.getSQLState == UniqueViolationSqlState => AlreadyAdded
      }
    } yield passkey

  override def findByUser(user: User): F[List[Passkey]] = transaction(passkeyDao.findByUserId(user.id))

  override def rename(user: User, credentialId: String, name: String): F[Passkey] =
    validateName(name).flatMap { validName =>
      transaction {
        findOwn(user, credentialId)
          .productL(passkeyDao.rename(user.id, credentialId, validName).one)
          .map(_.copy(name = validName))
      }
    }

  override def delete(user: User, credentialId: String): F[Passkey] =
    transaction(findOwn(user, credentialId).productL(passkeyDao.delete(user.id, credentialId).one))

  private def findOwn(user: User, credentialId: String): G[Passkey] =
    OptionT(passkeyDao.findByCredentialId(credentialId))
      .filter(_.userId == user.id)
      .getOrRaise(ResourceNotFoundException("Passkey not found"))

  private def confirmIdentity(user: User, secret: Secret, maybePassword: Option[Password]): F[Unit] =
    for {
      maybeSession <- authenticationKeyStore.get(AuthenticationTokenKey(secret))
      timestamp <- Clock[F].timestamp
      // Renewing a session does not change when it was issued
      isRecent = maybeSession.exists(_.issuedAt.plus(RecentSession).isAfter(timestamp))
      _ <- if (isRecent) Applicative[F].unit else maybePassword.fold(passwordRequired)(checkPassword(user, _))
    } yield ()

  private val passwordRequired: F[Unit] =
    ApplicativeThrow[F].raiseError(AuthorizationException("Enter your password to add a passkey"))

  // Not an AuthenticationException, which would also end the session of a user who mistyped their password
  private def checkPassword(user: User, password: Password): F[Unit] =
    OptionT(transaction(credentialsDao.findCredentialsByUserId(user.id)))
      .semiflatMap(credentials => passwordHashingService.checkPassword(password, credentials.hashedPassword))
      .filter(identity)
      .void
      .getOrElseF(invalid("Incorrect password"))

  private def validateName(name: String): F[String] = {
    val trimmed = name.trim
    if (trimmed.nonEmpty && trimmed.length <= MaxNameLength) Applicative[F].pure(trimmed)
    else invalid(s"The name must have 1 to $MaxNameLength characters")
  }

  private def relyingParty(users: List[User], passkeys: List[Passkey]): RelyingParty =
    RelyingParty
      .builder()
      .identity(RelyingPartyIdentity.builder().id(relyingPartyId).name(RelyingPartyName).build())
      .credentialRepository(new PasskeyCredentialRepository(users, passkeys))
      .origins(origins.asJava)
      .attestationConveyancePreference(AttestationConveyancePreference.NONE)
      .build()

  private def newCeremonyId: F[String] = RandomGenerator[F, UUID].generate.map(_.toString)

  /** The library wraps the options as navigator.credentials' argument, {"publicKey": options} */
  private def browserOptions(credentialsJson: String): F[Json] =
    Sync[F].fromEither(parse(credentialsJson).flatMap(_.hcursor.get[Json]("publicKey")))

  private def invalid[A](message: String): F[A] = ApplicativeThrow[F].raiseError(ValidationException(message))

  private def parseResponse[A](parse: => A)(reject: String => F[A]): F[A] =
    Sync[F]
      .delay(Option(parse)) // The library parses a JSON null as null
      .handleErrorWith(throwable => reject(throwable.getMessage).map(Option.apply))
      .flatMap(_.fold(reject("The credential is null"))(Applicative[F].pure))

  // The client only learns that it was rejected, and the reason is logged
  private def rejectLogin[A](reason: String): F[A] =
    logger.warn[F](s"Rejected a passkey login: ${singleLine(reason)}") *>
      ApplicativeThrow[F].raiseError(AuthenticationException("Unable to sign in with this passkey"))

  private def rejectRegistration[A](reason: String): F[A] =
    logger.warn[F](s"Rejected a new passkey: ${singleLine(reason)}") *> invalid("Unable to add this passkey")
}

object PasskeyServiceImpl {
  private val RelyingPartyName = "Video Downloader"

  private val RecentSession: Duration = Duration.ofMinutes(10)

  private val MaxNameLength = 100

  // WebAuthn's limit
  private val MaxUserHandleBytes = 64

  private val AlreadyAdded: ResourceConflictException =
    ResourceConflictException("This passkey has already been added")

  private val MaxLoggedReasonLength = 500

  // The library's messages quote the client's input, which could otherwise add lines of its own to the log
  private def singleLine(reason: String): String =
    String.valueOf(reason).take(MaxLoggedReasonLength).replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]+", " ")

  private final case class BackupFlags(eligible: Boolean, backedUp: Boolean)

  // The library marks these flags as deprecated only because they were added before the standard was final
  @nowarn("cat=deprecation")
  private def backupFlags(response: AuthenticatorResponse): BackupFlags = {
    val flags = response.getParsedAuthenticatorData.getFlags
    BackupFlags(flags.BE, flags.BS)
  }
}
