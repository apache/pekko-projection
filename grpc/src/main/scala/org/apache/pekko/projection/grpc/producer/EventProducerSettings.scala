/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2022-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.producer

import scala.concurrent.duration._
import scala.jdk.DurationConverters._

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange

import com.typesafe.config.Config

@ApiMayChange
object EventProducerSettings {
  private val DefaultTopicTagPrefix = "t:"
  private val DefaultKeepAliveInterval = 5.seconds

  def apply(system: ActorSystem[?]): EventProducerSettings =
    apply(system.settings.config.getConfig("pekko.projection.grpc.producer"))

  def apply(config: Config): EventProducerSettings = {

    new EventProducerSettings(
      queryPluginId = config.getString("query-plugin-id"),
      transformationParallelism = config.getInt("transformation-parallelism"),
      replayParallelism = config.getInt("filter.replay-parallelism"),
      topicTagPrefix =
        if (config.hasPath("filter.topic-tag-prefix")) config.getString("filter.topic-tag-prefix")
        else DefaultTopicTagPrefix,
      keepAliveInterval =
        if (config.hasPath("keep-alive-interval")) config.getDuration("keep-alive-interval").toScala
        else DefaultKeepAliveInterval)
  }

  /**
   * Java API: From the configuration `pekko.projection.grpc.producer`
   *
   * @since 2.0.0
   */
  def create(system: ActorSystem[?]): EventProducerSettings = apply(system)

  /**
   * Java API: From configuration with the same structure as `pekko.projection.grpc.producer`
   *
   * @since 2.0.0
   */
  def create(config: Config): EventProducerSettings = apply(config)
}

@ApiMayChange
final class EventProducerSettings private (
    val queryPluginId: String,
    val transformationParallelism: Int,
    val replayParallelism: Int,
    val topicTagPrefix: String,
    val keepAliveInterval: FiniteDuration) {

  require(transformationParallelism >= 1, "Configuration property [transformation-parallelism] must be >= 1.")
  require(replayParallelism >= 1, "Configuration property [replay-parallelism] must be >= 1.")
  require(topicTagPrefix != null && topicTagPrefix.nonEmpty,
    "Configuration property [topic-tag-prefix] must not be empty.")

  /**
   * The prefix identifying event tags as topics, by default `t:`.
   *
   * @since 2.0.0
   */
  def withTopicTagPrefix(prefix: String): EventProducerSettings =
    new EventProducerSettings(queryPluginId, transformationParallelism, replayParallelism, prefix, keepAliveInterval)

}
