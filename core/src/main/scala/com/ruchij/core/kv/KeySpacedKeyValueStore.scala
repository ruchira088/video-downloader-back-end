package com.ruchij.core.kv

import cats.Functor
import cats.implicits.*
import com.ruchij.core.kv.codecs.KVCodec
import com.ruchij.core.kv.keys.{KVStoreKey, KeySpace, KeySpacedKeyEncoder}

class KeySpacedKeyValueStore[F[_], K <: KVStoreKey, V](keySpace: KeySpace[K, V], keyValueStore: KeyValueStore[F])(using
  functor: Functor[F],
  keySpacedKeyEncoder: KeySpacedKeyEncoder[F, K],
  kvCodec: KVCodec[F, V]
) {
  def get(key: K): F[Option[V]] = keyValueStore.get[K, V](key)

  def put(key: K, value: V): F[Unit] = keyValueStore.put[K, V](key, value, key.maybeTtl.orElse(keySpace.maybeTtl)).void

  def take(key: K): F[Option[V]] = keyValueStore.take[K, V](key)

  def remove(key: K): F[Unit] = keyValueStore.remove(key).void
}
