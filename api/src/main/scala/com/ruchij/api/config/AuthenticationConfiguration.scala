package com.ruchij.api.config

import com.ruchij.core.config.PureConfigReaders.given
import pureconfig.ConfigReader

import scala.concurrent.duration.FiniteDuration

/** @param passkeyRelyingPartyId
  *   the domain that passkeys belong to: the front end's host, or a parent domain of it. Changing it makes every
  *   existing passkey unusable.
  * @param passkeyOrigins
  *   the front end's origins that may use passkeys, which are matched exactly
  */
final case class AuthenticationConfiguration(
  sessionDuration: FiniteDuration,
  passkeyRelyingPartyId: String = "localhost",
  passkeyOrigins: Set[String] = Set("https://localhost", "http://localhost:5173")
) derives ConfigReader
