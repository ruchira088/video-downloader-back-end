package com.ruchij.api.web.requests

import io.circe.Json

final case class PasskeyLoginRequest(ceremonyId: String, credential: Json)
