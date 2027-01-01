package com.ruchij.api.web.requests

import io.circe.Json

final case class PasskeyRegistrationRequest(ceremonyId: String, name: String, credential: Json)
