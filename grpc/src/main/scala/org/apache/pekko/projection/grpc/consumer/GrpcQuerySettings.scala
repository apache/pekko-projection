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

package org.apache.pekko.projection.grpc.consumer

import scala.collection.immutable
import scala.jdk.CollectionConverters._

import org.apache.pekko
import pekko.actor.ClassicActorSystemProvider
import pekko.annotation.ApiMayChange
import pekko.grpc.scaladsl.Metadata
import pekko.grpc.scaladsl.MetadataBuilder
import pekko.projection.grpc.consumer.scaladsl.GrpcReadJournal

import com.typesafe.config.Config

@ApiMayChange
object GrpcQuerySettings {

  /**
   * Scala API: From `Config` `pekko.projection.grpc.consumer` configuration section.
   */
  def apply(system: ClassicActorSystemProvider): GrpcQuerySettings =
    apply(system.classicSystem.settings.config.getConfig(GrpcReadJournal.Identifier))

  /**
   * Scala API: From `Config` corresponding to `pekko.projection.grpc.consumer` configuration section.
   */
  def apply(config: Config): GrpcQuerySettings = {
    val streamId = config.getString("stream-id")
    require(
      streamId != "",
      "Configuration property [stream-id] must be an id exposed by the producing side but was undefined on the consuming side.")

    val additionalHeaders: Option[Metadata] = {
      val map = config.getConfig("additional-request-headers").root.unwrapped.asScala.toMap.map {
        case (k, v) => k -> v.toString
      }
      if (map.isEmpty) None
      else
        Some(
          map
            .foldLeft(new MetadataBuilder()) {
              case (builder, (key, value)) =>
                builder.addText(key, value)
            }
            .build())
    }

    new GrpcQuerySettings(streamId, additionalHeaders, initialConsumerFilter = Vector.empty)
  }

  /**
   * Java API: From `Config` `pekko.projection.grpc.consumer` configuration section.
   */
  def create(system: ClassicActorSystemProvider): GrpcQuerySettings =
    apply(system)

  /**
   * Java API: From `Config` corresponding to `pekko.projection.grpc.consumer` configuration section.
   */
  def create(config: Config): GrpcQuerySettings =
    apply(config)

  /**
   * Scala API: Programmatic construction of GrpcQuerySettings
   *
   * @param streamId The stream id to consume. It is exposed by the producing side.
   */
  def apply(streamId: String): GrpcQuerySettings = {
    new GrpcQuerySettings(streamId, additionalRequestMetadata = None, initialConsumerFilter = Vector.empty)
  }

  /**
   * Java API: Programmatic construction of GrpcQuerySettings
   *
   * @param streamId The stream id to consume. It is exposed by the producing side.
   */
  def create(streamId: String): GrpcQuerySettings = {
    new GrpcQuerySettings(streamId, additionalRequestMetadata = None, initialConsumerFilter = Vector.empty)
  }
}

@ApiMayChange
final class GrpcQuerySettings private (
    val streamId: String,
    val additionalRequestMetadata: Option[Metadata],
    /** @since 2.0.0 */
    val initialConsumerFilter: immutable.Seq[ConsumerFilter.FilterCriteria]) {
  require(
    streamId != "",
    "streamId must be an id exposed by the producing side but was undefined on the consuming side.")

  /**
   * Additional request metadata, for authentication/authorization of the request on the remote side.
   */
  def withAdditionalRequestMetadata(metadata: Metadata): GrpcQuerySettings =
    copy(additionalRequestMetadata = Option(metadata))

  /**
   * Scala API: Set the initial consumer filter to use for events. Should only be used for static, up front consumer
   * filters. The criteria are added to the current filter of the stream id each time a `GrpcReadJournal` is created
   * with these settings, so criteria that have been removed with [[ConsumerFilter]] in the meantime are added again.
   *
   * @since 2.0.0
   */
  def withInitialConsumerFilter(
      initialConsumerFilter: immutable.Seq[ConsumerFilter.FilterCriteria]): GrpcQuerySettings =
    copy(initialConsumerFilter = initialConsumerFilter)

  /**
   * Java API: Set the initial consumer filter to use for events. Should only be used for static, up front consumer
   * filters. The criteria are added to the current filter of the stream id each time a `GrpcReadJournal` is created
   * with these settings, so criteria that have been removed with [[ConsumerFilter]] in the meantime are added again.
   *
   * @since 2.0.0
   */
  def withInitialConsumerFilter(
      initialConsumerFilter: java.util.List[? <: ConsumerFilter.FilterCriteria]): GrpcQuerySettings =
    copy(initialConsumerFilter = initialConsumerFilter.asScala.toVector)

  private def copy(
      additionalRequestMetadata: Option[Metadata] = additionalRequestMetadata,
      initialConsumerFilter: immutable.Seq[ConsumerFilter.FilterCriteria] = initialConsumerFilter): GrpcQuerySettings =
    new GrpcQuerySettings(streamId, additionalRequestMetadata, initialConsumerFilter)

}
