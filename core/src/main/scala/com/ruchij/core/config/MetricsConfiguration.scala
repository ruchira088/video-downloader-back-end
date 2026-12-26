package com.ruchij.core.config

import com.comcast.ip4s.{Host, Port}
import com.ruchij.core.config.PureConfigReaders.given
import pureconfig.ConfigReader

final case class MetricsConfiguration(host: Host, port: Port) derives ConfigReader
