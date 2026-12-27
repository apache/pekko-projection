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

package org.apache.pekko.projection.grpc.producer.javadsl

import java.util.Optional

import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.grpc.GrpcClientSettings
import pekko.grpc.javadsl.Metadata
import pekko.grpc.scaladsl.MetadataBuilder
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.ProjectionContext
import pekko.projection.grpc.internal.EventPusher
import pekko.stream.javadsl.FlowWithContext

/**
 * An active producer for event producer push that can be started on the producer to connect to consumers to
 * push events, for example to run a projection piercing firewalls or NAT. A producer can push events for multiple
 * entities but no two producers are allowed to push events for the same entity.
 *
 * The event consumer service is not needed for normal projections over gRPC where the consuming side can access and
 * initiate connections to the producing side.
 *
 * Expects an [[org.apache.pekko.projection.grpc.consumer.javadsl.EventProducerPushDestination]] gRPC service
 * to be set up to accept the events on the consuming side.
 *
 * @since 2.0.0
 */
@ApiMayChange
object EventProducerPush {

  /**
   * @param originId Unique producer identifier showing where the events came from/was produced
   * @param eventProducerSource The entity type and stream id of the events, and how to filter and transform them
   * @param connectionMetadata Additional metadata to pass to the consumer when connecting
   * @param grpcClientSettings Where to connect and push the events
   */
  def create[Event](
      originId: String,
      eventProducerSource: EventProducerSource,
      connectionMetadata: Metadata,
      grpcClientSettings: GrpcClientSettings): EventProducerPush[Event] =
    new EventProducerPush[Event](originId, eventProducerSource, Optional.of(connectionMetadata), grpcClientSettings)

  /**
   * @param originId Unique producer identifier showing where the events came from/was produced
   * @param eventProducerSource The entity type and stream id of the events, and how to filter and transform them
   * @param grpcClientSettings Where to connect and push the events
   */
  def create[Event](
      originId: String,
      eventProducerSource: EventProducerSource,
      grpcClientSettings: GrpcClientSettings): EventProducerPush[Event] =
    new EventProducerPush[Event](originId, eventProducerSource, Optional.empty(), grpcClientSettings)

}

/**
 * @since 2.0.0
 */
@ApiMayChange
final class EventProducerPush[Event] private (
    val originId: String,
    val eventProducerSource: EventProducerSource,
    val connectionMetadata: Optional[Metadata],
    val grpcClientSettings: GrpcClientSettings) {

  /**
   * The handler to use with an at-least-once flow projection. An envelope is emitted when the consumer has
   * stored the event. The gRPC client is closed when the `ActorSystem` is terminated.
   */
  def handler(system: ActorSystem[?])
      : FlowWithContext[EventEnvelope[Event], ProjectionContext, Done, ProjectionContext, NotUsed] =
    EventPusher[Event](
      originId,
      grpcClientSettings,
      eventProducerSource.asScala,
      connectionMetadata.toScala.fold(MetadataBuilder.empty)(_.asScala))(system).asJava

}
