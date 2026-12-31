package com.ruchij.batch.config

import pureconfig.ConfigReader

final case class EmailConfiguration(
  provider: String = "mailpit",
  sender: String = "no-reply@localhost",
  resetUrl: String = "http://localhost:8000/users/reset-password",
  mailpitHost: String = "localhost",
  mailpitPort: Int = 1025,
  sesRegion: String = "ap-southeast-2"
) derives ConfigReader
