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

import java.util.function.{ Function => JFunction, Predicate }

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.annotation.InternalApi
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.grpc.internal.TopicFilter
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
      source.snapshotTransformation.map(transform => (snapshot: Any) => transform(snapshot)),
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
    val producerFilter: Predicate[EventEnvelope[Any]],
    snapshotTransformation: Option[JFunction[Any, Any]],
    replicatedEventOriginFilter: Option[EventOriginFilter]) {
  require(producerFilter ne null, "Producer filter must not be null")

  def this(
      entityType: String,
      streamId: String,
      transformation: Transformation,
      settings: EventProducerSettings,
      producerFilter: Predicate[EventEnvelope[Any]]) =
    this(
      entityType,
      streamId,
      transformation,
      settings,
      producerFilter,
      snapshotTransformation = None,
      replicatedEventOriginFilter = None)

  def this(entityType: String, streamId: String, transformation: Transformation, settings: EventProducerSettings) =
    this(entityType, streamId, transformation, settings, producerFilter = _ => true)

  /**
   * Replace the producer filter with a topic expression against tags with the configured topic prefix.
   * `+` matches one level, and a final `#` matches zero or more levels. A lone `#` includes all events,
   * even if they are not tagged with a topic. Like other producer filters, this does not filter replay.
   *
   * @since 2.0.0
   */
  def withTopicProducerFilter(topicExpression: String): EventProducerSource =
    withProducerFilter[Any](TopicFilter(topicExpression, settings.topicTagPrefix).apply)

  def withProducerFilter[Event](
      producerFilter: Predicate[? >: EventEnvelope[Event]]): EventProducerSource =
    new EventProducerSource(
      entityType,
      streamId,
      transformation,
      settings,
      producerFilter.asInstanceOf[Predicate[EventEnvelope[Any]]],
      snapshotTransformation,
      replicatedEventOriginFilter)

  /**
   * Start live queries and entity replays from snapshots when they are available.
   * The journal must implement the snapshot variants of both queries. The `transform`
   * function must not be `null` and must return a non-null event that can initialize
   * the consumer's state (use [[Transformation]] to omit events). On the live stream,
   * the converted snapshot envelope is evaluated against any producer or consumer filter
   * (entity replays bypass those filters) and then passed through this source's normal
   * event transformation.
   *
   * @since 2.0.0
   */
  def withStartingFromSnapshots[Snapshot, Event](
      transform: JFunction[? >: Snapshot, ? <: Event]): EventProducerSource = {
    require(transform ne null, "Snapshot transformation must not be null")
    new EventProducerSource(
      entityType,
      streamId,
      transformation,
      settings,
      producerFilter,
      Some(transform.asInstanceOf[JFunction[Any, Any]]),
      replicatedEventOriginFilter)
  }

  def asScala: scaladsl.EventProducer.EventProducerSource = {
    val source = scaladsl.EventProducer.EventProducerSource(
      entityType,
      streamId,
      transformation.delegate,
      settings,
      producerFilter.test)
    val withSnapshots =
      snapshotTransformation.fold(source)(transform => source.withStartingFromSnapshots(transform.apply))
    replicatedEventOriginFilter.fold(withSnapshots)(withSnapshots.withReplicatedEventOriginFilter)
  }
}
