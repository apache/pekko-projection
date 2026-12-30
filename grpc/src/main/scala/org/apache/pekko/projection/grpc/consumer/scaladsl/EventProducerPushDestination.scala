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

package org.apache.pekko.projection.grpc.consumer.scaladsl

import scala.concurrent.Future
import scala.reflect.ClassTag

import com.google.protobuf.Descriptors

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.annotation.InternalApi
import pekko.grpc.scaladsl.Metadata
import pekko.http.scaladsl.model.HttpRequest
import pekko.http.scaladsl.model.HttpResponse
import pekko.persistence.Persistence
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.PersistenceId
import pekko.projection.grpc.consumer.ConsumerFilter.FilterCriteria
import pekko.projection.grpc.consumer.EventProducerPushDestinationSettings
import pekko.projection.grpc.internal.EventPusherConsumerServiceImpl
import pekko.projection.grpc.internal.ProtoAnySerialization.Prefer
import pekko.projection.grpc.internal.proto.EventConsumerServicePowerApiHandler
import pekko.projection.grpc.replication.scaladsl.ReplicationSettings

/**
 * A passive consumer service for event producer push that can be bound as a gRPC endpoint accepting active producers
 * pushing events, for example to run a projection piercing firewalls or NAT. Events are stored directly in the
 * configured journal and can then be consumed through a local projection. A producer can push events for multiple
 * entities but no two producers are allowed to push events for the same entity.
 *
 * The event consumer service is not needed for normal projections over gRPC where the consuming side can access and
 * initiate connections to the producing side.
 *
 * Producers are started using the [[org.apache.pekko.projection.grpc.producer.scaladsl.EventProducerPush]] API.
 *
 * @since 2.0.0
 */
@ApiMayChange
object EventProducerPushDestination {

  /**
   * @param acceptedStreamId Only accept this stream id, deny others
   * @param protobufDescriptors When using protobuf as event wire format, rather than direct Pekko Serialization,
   *                            all message descriptors needs to be listed up front when creating the destination.
   *                            If not using protobuf encoded events, use an empty list.
   */
  def apply(acceptedStreamId: String, protobufDescriptors: Seq[Descriptors.FileDescriptor])(
      implicit system: ActorSystem[?]): EventProducerPushDestination =
    new EventProducerPushDestination(
      journalPluginId = None,
      acceptedStreamId,
      transformationForOrigin = (_, _) => Transformation.identity,
      interceptor = None,
      filters = Nil,
      protobufDescriptors,
      EventProducerPushDestinationSettings(system),
      replicationSettings = None)

  @ApiMayChange
  object Transformation {

    /**
     * No transformation. Pass through each event as is. This is also the starting point for registering
     * transformations. Events without a registered transformation are passed through as is.
     */
    val identity: Transformation =
      new Transformation(Map.empty, Predef.identity)
  }

  /**
   * Transformation of incoming pushed events from the producer to the internal representation stored in the journal
   * and seen by local projections. Start from [[Transformation.identity]] when defining transformations.
   *
   * Several transformations can be registered for the same type of event, and they are then applied in the order that
   * they were registered. The type is the type of the event from the producer, so a transformation that is registered
   * after a transformation of the payload must be able to handle the transformed event. No more transformations are
   * applied to the payload and the tags after the event has been excluded.
   */
  @ApiMayChange
  final class Transformation private (
      typedMappers: Map[Class[?], EventEnvelope[Any] => EventEnvelope[Any]],
      untypedMappers: EventEnvelope[Any] => EventEnvelope[Any]) {

    /**
     * Add or replace tags for incoming events
     */
    def registerTagMapper[A: ClassTag](f: EventEnvelope[A] => Set[String]): Transformation =
      appendMapper[A](envelope => envelope.withTags(f(envelope.asInstanceOf[EventEnvelope[A]])))

    /**
     * Transform incoming persistence ids, care must be taken to produce a valid persistence id and to always map the
     * same incoming persistence id to the same stored persistence id to not introduce gaps in the sequence numbers
     * and break consuming projections.
     *
     * Note that the function is also called for events that have been filtered, and those have no payload.
     */
    def registerPersistenceIdMapper(f: EventEnvelope[Any] => String)(
        implicit system: ActorSystem[?]): Transformation = {
      val mapId = { (envelope: EventEnvelope[Any]) =>
        val newPid = f(envelope)
        if (newPid == envelope.persistenceId)
          envelope
        else
          envelope.withPersistenceId(
            newPid,
            PersistenceId.extractEntityType(newPid),
            Persistence(system).sliceForPersistenceId(newPid))
      }
      // must be untyped, filtered events that are not mapped the same way would cause gaps in the sequence numbers
      new Transformation(typedMappers, untypedMappers.andThen(mapId))
    }

    /**
     * Transform incoming event payloads.
     *
     * Events can be excluded by mapping the payload to `None`.
     */
    def registerMapper[A: ClassTag, B](f: A => Option[B]): Transformation =
      registerEnvelopeMapper[A, B](envelope => f(envelope.event))

    /**
     * Transform incoming event payloads, with access to the entire envelope for additional metadata.
     *
     * Events can be excluded by mapping the payload to `None`.
     */
    def registerEnvelopeMapper[A: ClassTag, B](f: EventEnvelope[A] => Option[B]): Transformation =
      appendMapper[A](envelope => envelope.withEventOption(f(envelope.asInstanceOf[EventEnvelope[A]])))

    /**
     * Transform all incoming event payloads, after the transformations that are registered for a specific type.
     *
     * Events can be excluded by mapping the payload to `None`.
     */
    def registerOrElsePayloadMapper(f: EventEnvelope[Any] => Option[Any]): Transformation =
      new Transformation(typedMappers,
        untypedMappers.andThen(whenPayload(envelope => envelope.withEventOption(f(envelope)))))

    private[pekko] def apply(envelope: EventEnvelope[Any]): EventEnvelope[Any] = {
      val typedMapper = envelope.eventOption.flatMap(event => typedMappers.get(event.getClass))
      untypedMappers(typedMapper.fold(envelope)(_.apply(envelope)))
    }

    private def appendMapper[A: ClassTag](f: EventEnvelope[Any] => EventEnvelope[Any]): Transformation = {
      val clazz = implicitly[ClassTag[A]].runtimeClass
      // chain if there are multiple for the same type
      val mapper = typedMappers.get(clazz).fold(f)(_.andThen(whenPayload(f)))
      new Transformation(typedMappers.updated(clazz, mapper), untypedMappers)
    }

    private def whenPayload(
        f: EventEnvelope[Any] => EventEnvelope[Any]): EventEnvelope[Any] => EventEnvelope[Any] =
      envelope => if (envelope.eventOption.isEmpty) envelope else f(envelope)

  }

  /**
   * The gRPC route that can be included in a Pekko HTTP server.
   */
  def grpcServiceHandler(destination: EventProducerPushDestination)(
      implicit system: ActorSystem[?]): PartialFunction[HttpRequest, Future[HttpResponse]] =
    grpcServiceHandler(Set(destination))

  /**
   * The gRPC route that can be included in a Pekko HTTP server.
   *
   * @param destinations All destinations that should be available, each must have a unique stream id
   */
  def grpcServiceHandler(destinations: Set[EventProducerPushDestination])(
      implicit system: ActorSystem[?]): PartialFunction[HttpRequest, Future[HttpResponse]] =
    EventConsumerServicePowerApiHandler.partial(new EventPusherConsumerServiceImpl(destinations, Prefer.Scala))

}

/**
 * @since 2.0.0
 */
@ApiMayChange
final class EventProducerPushDestination private[pekko] (
    val journalPluginId: Option[String],
    val acceptedStreamId: String,
    val transformationForOrigin: (String, Metadata) => EventProducerPushDestination.Transformation,
    val interceptor: Option[EventDestinationInterceptor],
    val filters: Seq[FilterCriteria],
    val protobufDescriptors: Seq[Descriptors.FileDescriptor],
    val settings: EventProducerPushDestinationSettings,
    /** INTERNAL API */
    @InternalApi
    private[pekko] val replicationSettings: Option[ReplicationSettings[?]]) {
  import EventProducerPushDestination._

  require(acceptedStreamId.nonEmpty, "Stream id must not be empty")

  def withInterceptor(interceptor: EventDestinationInterceptor): EventProducerPushDestination =
    copy(interceptor = Some(interceptor))

  /**
   * The journal to store the events in. The default journal is used if this is not defined.
   */
  def withJournalPluginId(journalPluginId: String): EventProducerPushDestination =
    copy(journalPluginId = Some(journalPluginId))

  def withSettings(settings: EventProducerPushDestinationSettings): EventProducerPushDestination =
    copy(settings = settings)

  /**
   * @param transformation A transformation to use for all events.
   */
  def withTransformation(transformation: Transformation): EventProducerPushDestination =
    copy(transformationForOrigin = (_, _) => transformation)

  /**
   * @param transformationForOrigin A function to create a transformation from the origin id and request metadata
   *                                of an active event producer connecting to the consumer. Invoked once per stream
   *                                so that transformations can be individual to each producer, for example modify
   *                                the persistence id or tags to include the origin id.
   */
  def withTransformationForOrigin(
      transformationForOrigin: (String, Metadata) => Transformation): EventProducerPushDestination =
    copy(transformationForOrigin = transformationForOrigin)

  /**
   * Filter incoming streams, at producer side, with these filters
   */
  def withConsumerFilters(filters: Seq[FilterCriteria]): EventProducerPushDestination =
    copy(filters = filters)

  /**
   * INTERNAL API: The events are for a Replicated Event Sourced entity, and are sent to the entities instead of
   * being stored in the journal.
   */
  @InternalApi
  private[pekko] def withEdgeReplication(replicationSettings: ReplicationSettings[?]): EventProducerPushDestination =
    copy(replicationSettings = Some(replicationSettings))

  private def copy(
      journalPluginId: Option[String] = journalPluginId,
      transformationForOrigin: (String, Metadata) => Transformation = transformationForOrigin,
      interceptor: Option[EventDestinationInterceptor] = interceptor,
      filters: Seq[FilterCriteria] = filters,
      settings: EventProducerPushDestinationSettings = settings,
      replicationSettings: Option[ReplicationSettings[?]] = replicationSettings): EventProducerPushDestination =
    new EventProducerPushDestination(
      journalPluginId,
      acceptedStreamId,
      transformationForOrigin,
      interceptor,
      filters,
      protobufDescriptors,
      settings,
      replicationSettings)
}
