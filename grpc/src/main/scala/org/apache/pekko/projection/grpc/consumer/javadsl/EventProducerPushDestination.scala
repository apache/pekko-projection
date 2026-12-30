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

package org.apache.pekko.projection.grpc.consumer.javadsl

import java.util.Collections
import java.util.Optional
import java.util.concurrent.CompletionStage
import java.util.function.BiFunction
import java.util.{ List => JList }
import java.util.{ Set => JSet }

import scala.concurrent.ExecutionContext
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._
import scala.jdk.OptionConverters._

import com.google.protobuf.Descriptors

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.annotation.InternalApi
import pekko.grpc.internal.JavaMetadataImpl
import pekko.grpc.javadsl.Metadata
import pekko.http.javadsl.model.HttpRequest
import pekko.http.javadsl.model.HttpResponse
import pekko.japi.function.{ Function => JapiFunction }
import pekko.projection.grpc.consumer.ConsumerFilter.FilterCriteria
import pekko.projection.grpc.consumer.EventProducerPushDestinationSettings
import pekko.projection.grpc.consumer.scaladsl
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
 * Producers are started using the [[org.apache.pekko.projection.grpc.producer.javadsl.EventProducerPush]] API.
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
  def create(
      acceptedStreamId: String,
      protobufDescriptors: JList[Descriptors.FileDescriptor],
      system: ActorSystem[?]): EventProducerPushDestination =
    new EventProducerPushDestination(
      journalPluginId = Optional.empty(),
      acceptedStreamId,
      transformationForOrigin = (_, _) => Transformation.identity,
      interceptor = Optional.empty(),
      filters = Collections.emptyList(),
      protobufDescriptors,
      EventProducerPushDestinationSettings.create(system),
      replicationSettings = None)

  /**
   * The gRPC route that can be included in a Pekko HTTP server.
   */
  def grpcServiceHandler(
      destination: EventProducerPushDestination,
      system: ActorSystem[?]): JapiFunction[HttpRequest, CompletionStage[HttpResponse]] =
    grpcServiceHandler(Collections.singleton(destination), system)

  /**
   * The gRPC route that can be included in a Pekko HTTP server.
   *
   * @param destinations All destinations that should be available, each must have a unique stream id
   */
  def grpcServiceHandler(
      destinations: JSet[EventProducerPushDestination],
      system: ActorSystem[?]): JapiFunction[HttpRequest, CompletionStage[HttpResponse]] = {
    implicit val sys: ActorSystem[?] = system
    val service = new EventPusherConsumerServiceImpl(destinations.asScala.map(_.asScala).toSet, Prefer.Java)
    val handler = EventConsumerServicePowerApiHandler(service)
    new JapiFunction[HttpRequest, CompletionStage[HttpResponse]] {
      override def apply(request: HttpRequest): CompletionStage[HttpResponse] =
        handler(request.asInstanceOf[pekko.http.scaladsl.model.HttpRequest])
          .map(_.asInstanceOf[HttpResponse])(ExecutionContext.parasitic)
          .asJava
    }
  }

  /**
   * INTERNAL API
   */
  @InternalApi
  private[pekko] def fromScala(scalaDestination: scaladsl.EventProducerPushDestination): EventProducerPushDestination =
    new EventProducerPushDestination(
      scalaDestination.journalPluginId.toJava,
      scalaDestination.acceptedStreamId,
      (originId, metadata) =>
        Transformation.adapted(scalaDestination.transformationForOrigin(originId, metadata.asScala)),
      scalaDestination.interceptor
        .map[EventDestinationInterceptor](scalaInterceptor =>
          (streamId, metadata) => scalaInterceptor.intercept(streamId, metadata.asScala).asJava)
        .toJava,
      scalaDestination.filters.asJava,
      scalaDestination.protobufDescriptors.asJava,
      scalaDestination.settings,
      scalaDestination.replicationSettings)

}

/**
 * @since 2.0.0
 */
@ApiMayChange
final class EventProducerPushDestination private (
    val journalPluginId: Optional[String],
    val acceptedStreamId: String,
    val transformationForOrigin: BiFunction[String, Metadata, Transformation],
    val interceptor: Optional[EventDestinationInterceptor],
    val filters: JList[FilterCriteria],
    val protobufDescriptors: JList[Descriptors.FileDescriptor],
    val settings: EventProducerPushDestinationSettings,
    /** INTERNAL API */
    @InternalApi
    private[pekko] val replicationSettings: Option[ReplicationSettings[?]]) {

  def withInterceptor(interceptor: EventDestinationInterceptor): EventProducerPushDestination =
    copy(interceptor = Optional.of(interceptor))

  /**
   * The journal to store the events in. The default journal is used if this is not defined.
   */
  def withJournalPluginId(journalPluginId: String): EventProducerPushDestination =
    copy(journalPluginId = Optional.of(journalPluginId))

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
      transformationForOrigin: BiFunction[? >: String, ? >: Metadata, Transformation]): EventProducerPushDestination =
    copy(transformationForOrigin = (originId, metadata) => transformationForOrigin(originId, metadata))

  /**
   * Filter incoming streams, at producer side, with these filters
   */
  def withConsumerFilters(filters: JList[? <: FilterCriteria]): EventProducerPushDestination =
    copy(filters = Collections.unmodifiableList(filters))

  private def copy(
      journalPluginId: Optional[String] = journalPluginId,
      transformationForOrigin: BiFunction[String, Metadata, Transformation] = transformationForOrigin,
      interceptor: Optional[EventDestinationInterceptor] = interceptor,
      filters: JList[FilterCriteria] = filters,
      settings: EventProducerPushDestinationSettings = settings): EventProducerPushDestination =
    new EventProducerPushDestination(
      journalPluginId,
      acceptedStreamId,
      transformationForOrigin,
      interceptor,
      filters,
      protobufDescriptors,
      settings,
      replicationSettings)

  /**
   * INTERNAL API
   */
  @InternalApi
  private[pekko] def asScala: scaladsl.EventProducerPushDestination =
    new scaladsl.EventProducerPushDestination(
      journalPluginId.toScala,
      acceptedStreamId,
      (originId, metadata) => transformationForOrigin(originId, new JavaMetadataImpl(metadata)).delegate,
      interceptor.toScala.map(javaInterceptor =>
        (streamId, metadata) => javaInterceptor.intercept(streamId, new JavaMetadataImpl(metadata)).asScala),
      filters.asScala.toVector,
      protobufDescriptors.asScala.toVector,
      settings,
      replicationSettings)
}
