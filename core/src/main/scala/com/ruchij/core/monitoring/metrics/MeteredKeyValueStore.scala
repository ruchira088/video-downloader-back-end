package com.ruchij.core.monitoring.metrics

import cats.effect.kernel.Async
import com.ruchij.core.kv.KeyValueStore
import com.ruchij.core.kv.codecs.{KVDecoder, KVEncoder}
import com.ruchij.core.monitoring.metrics.Metrics.*

import scala.concurrent.duration.FiniteDuration

class MeteredKeyValueStore[F[_]: Async](metrics: Metrics[F], keySpace: String, val delegate: KeyValueStore[F])
    extends KeyValueStore[F] {
  override type InsertionResult = delegate.InsertionResult
  override type DeletionResult = delegate.DeletionResult

  override def get[K: KVEncoder[F, *], V: KVDecoder[F, *]](key: K): F[Option[V]] =
    time("get")(delegate.get[K, V](key))

  override def put[K: KVEncoder[F, *], V: KVEncoder[F, *]](
    key: K,
    value: V,
    maybeTtl: Option[FiniteDuration]
  ): F[InsertionResult] =
    time("put")(delegate.put[K, V](key, value, maybeTtl))

  override def take[K: KVEncoder[F, *], V: KVDecoder[F, *]](key: K): F[Option[V]] =
    time("take")(delegate.take[K, V](key))

  override def remove[K: KVEncoder[F, *]](key: K): F[DeletionResult] =
    time("remove")(delegate.remove[K](key))

  private def time[A](operation: String)(fa: F[A]): F[A] =
    metrics.time(TimerMetric.KeyValueStoreOperation, "key.space" -> keySpace, "operation" -> operation)(fa)
}
