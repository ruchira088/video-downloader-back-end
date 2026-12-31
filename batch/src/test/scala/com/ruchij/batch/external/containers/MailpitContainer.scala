package com.ruchij.batch.external.containers

import cats.effect.{Resource, Sync}
import com.ruchij.batch.config.EmailConfiguration
import com.ruchij.core.external.containers.ContainerCoreResourcesProvider
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait

class MailpitContainer extends GenericContainer[MailpitContainer]("axllent/mailpit:v1.27.8") {
  addExposedPort(1025)
  addExposedPort(8025)
  setWaitStrategy(Wait.forHttp("/").forPort(8025))

  def config: EmailConfiguration = EmailConfiguration(mailpitHost = getHost, mailpitPort = getMappedPort(1025))
  def inbox: String = s"http://$getHost:${getMappedPort(8025)}"
}

object MailpitContainer {
  def create[F[_]: Sync]: Resource[F, MailpitContainer] =
    Resource
      .eval(Sync[F].delay(new MailpitContainer))
      .flatMap(container => ContainerCoreResourcesProvider.start(container))
}
