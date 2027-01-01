package com.ruchij.api.web.requests

import com.ruchij.api.services.authentication.AuthenticationService.Password

final case class PasskeyRegistrationOptionsRequest(password: Option[Password])
