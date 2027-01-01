package com.ruchij.core.services.config.models

import com.ruchij.core.daos.workers.models.WorkerStatus
import com.ruchij.core.kv.keys.{KVStoreKey, KeySpace}

/** Configuration that is written by the API, and read by the API and batch */
sealed trait ApiConfigKey[A] extends ConfigKey with KVStoreKey

object ApiConfigKey {
  case object WorkerStatus extends ApiConfigKey[WorkerStatus] { self =>
    override val key: String = "worker-status"
  }

  given ApiConfigKeySpace: KeySpace[ApiConfigKey[?], String] {
    override val name: String = "api-config"
  }
}
