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

package org.apache.pekko.projection.grpc.producer.javadsl

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.annotation.InternalApi
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.producer.scaladsl
import pekko.projection.grpc.replication.internal.EventOriginFilter

@ApiMayChange
object EventProducerSource {

  /**
   * INTERNAL API
   */
  @InternalApi private[pekko] def fromScala(
      source: scaladsl.EventProducer.EventProducerSource): EventProducerSource =
    new EventProducerSource(
      source.entityType,
      source.streamId,
      source.transformation.toJava,
      source.settings,
      source.producerFilter.apply(_),
      source.replicatedEventOriginFilter)
}

/**
 * @param entityType The internal entity type name
 * @param streamId The public, logical, stream id that consumers use to consume this source
 * @param transformation Transformations for turning the internal events to public message types
 * @param settings The event producer settings used (can be shared for multiple sources)
 */
@ApiMayChange
final class EventProducerSource private (
    val entityType: String,
    val streamId: String,
    val transformation: Transformation,
    val settings: EventProducerSettings,
    val producerFilter: java.util.function.Predicate[EventEnvelope[Any]],
    replicatedEventOriginFilter: Option[EventOriginFilter]) {

  def this(
      entityType: String,
      streamId: String,
      transformation: Transformation,
      settings: EventProducerSettings,
      producerFilter: java.util.function.Predicate[EventEnvelope[Any]]) =
    this(entityType, streamId, transformation, settings, producerFilter, replicatedEventOriginFilter = None)

  def this(entityType: String, streamId: String, transformation: Transformation, settings: EventProducerSettings) =
    this(entityType, streamId, transformation, settings, producerFilter = _ => true, replicatedEventOriginFilter = None)

  def withProducerFilter[Event](
      producerFilter: java.util.function.Predicate[EventEnvelope[Event]]): EventProducerSource =
    new EventProducerSource(
      entityType,
      streamId,
      transformation,
      settings,
      producerFilter.asInstanceOf[java.util.function.Predicate[EventEnvelope[Any]]],
      replicatedEventOriginFilter)

  def asScala: scaladsl.EventProducer.EventProducerSource = {
    val source = scaladsl.EventProducer.EventProducerSource(
      entityType,
      streamId,
      transformation.delegate,
      settings,
      producerFilter.test)
    replicatedEventOriginFilter.fold(source)(source.withReplicatedEventOriginFilter)
  }
}
