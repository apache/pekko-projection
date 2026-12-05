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

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange
import com.typesafe.config.Config

@ApiMayChange
object EventProducerSettings {
  private val DefaultTopicTagPrefix = "t:"

  def apply(system: ActorSystem[?]): EventProducerSettings =
    apply(system.settings.config.getConfig("pekko.projection.grpc.producer"))

  def apply(config: Config): EventProducerSettings = {

    new EventProducerSettings(
      queryPluginId = config.getString("query-plugin-id"),
      transformationParallelism = config.getInt("transformation-parallelism"),
      replayParallelism = config.getInt("filter.replay-parallelism"),
      topicTagPrefix =
        if (config.hasPath("filter.topic-tag-prefix")) config.getString("filter.topic-tag-prefix")
        else DefaultTopicTagPrefix)
  }
}

@ApiMayChange
final class EventProducerSettings private (
    val queryPluginId: String,
    val transformationParallelism: Int,
    val replayParallelism: Int,
    val topicTagPrefix: String) {

  // Keep the constructor descriptor available to existing Java binaries.
  private[producer] def this(queryPluginId: String, transformationParallelism: Int, replayParallelism: Int) =
    this(queryPluginId, transformationParallelism, replayParallelism, EventProducerSettings.DefaultTopicTagPrefix)

  require(transformationParallelism >= 1, "Configuration property [transformation-parallelism] must be >= 1.")
  require(replayParallelism >= 1, "Configuration property [replay-parallelism] must be >= 1.")
  require(topicTagPrefix != null && topicTagPrefix.nonEmpty,
    "Configuration property [topic-tag-prefix] must not be empty.")

  /** The prefix identifying event tags as topics, by default `t:`. */
  def withTopicTagPrefix(prefix: String): EventProducerSettings =
    new EventProducerSettings(queryPluginId, transformationParallelism, replayParallelism, prefix)

}
