/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.consumer

import java.time.{ Duration => JDuration }

import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters._

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange

import com.typesafe.config.Config

/**
 * @since 2.0.0
 */
@ApiMayChange
object EventProducerPushDestinationSettings {

  /**
   * Scala API: From the configuration `pekko.projection.grpc.consumer.push-destination`
   */
  def apply(system: ActorSystem[?]): EventProducerPushDestinationSettings =
    apply(system.settings.config.getConfig("pekko.projection.grpc.consumer.push-destination"))

  /**
   * Scala API: From configuration with the same structure as `pekko.projection.grpc.consumer.push-destination`
   */
  def apply(config: Config): EventProducerPushDestinationSettings =
    apply(
      parallelism = config.getInt("parallelism"),
      journalWriteTimeout = config.getDuration("journal-write-timeout").toScala)

  /**
   * Scala API
   */
  def apply(parallelism: Int, journalWriteTimeout: FiniteDuration): EventProducerPushDestinationSettings =
    new EventProducerPushDestinationSettings(parallelism, journalWriteTimeout)

  /**
   * Java API: From the configuration `pekko.projection.grpc.consumer.push-destination`
   */
  def create(system: ActorSystem[?]): EventProducerPushDestinationSettings = apply(system)

  /**
   * Java API: From configuration with the same structure as `pekko.projection.grpc.consumer.push-destination`
   */
  def create(config: Config): EventProducerPushDestinationSettings = apply(config)

  /**
   * Java API
   */
  def create(parallelism: Int, journalWriteTimeout: JDuration): EventProducerPushDestinationSettings =
    apply(parallelism, journalWriteTimeout.toScala)
}

/**
 * @since 2.0.0
 */
@ApiMayChange
final class EventProducerPushDestinationSettings private (
    val parallelism: Int,
    val journalWriteTimeout: FiniteDuration) {
  require(parallelism >= 1, "Configuration property [parallelism] must be >= 1.")
}
