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

package org.apache.pekko.projection.grpc.producer.scaladsl

import scala.concurrent.Future

import org.apache.pekko
import pekko.Done
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.ActorContext
import pekko.grpc.GrpcClientSettings
import pekko.grpc.GrpcServiceException
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.Http.ServerBinding
import pekko.persistence.query.Offset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.projection.ProjectionBehavior
import pekko.projection.ProjectionId
import pekko.projection.eventsourced.scaladsl.EventSourcedProvider
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource
import pekko.projection.r2dbc.scaladsl.R2dbcProjection
import com.google.protobuf.Descriptors
import io.grpc.Status

object EventProducerPushSample {

  private val protoDescriptors: Seq[Descriptors.FileDescriptor] = Nil

  def consumerSetup()(implicit system: ActorSystem[?]): Future[ServerBinding] = {
    // #consumerSetup
    val destination = EventProducerPushDestination("stream-id", protoDescriptors)

    val bound: Future[ServerBinding] =
      Http()
        .newServerAt("127.0.0.1", 8080)
        .bind(EventProducerPushDestination.grpcServiceHandler(destination))
    // #consumerSetup
    bound
  }

  def consumerFilters()(implicit system: ActorSystem[?]): EventProducerPushDestination = {
    // #consumerFilters
    val destination =
      EventProducerPushDestination("stream-id", protoDescriptors)
        .withConsumerFilters(List(ConsumerFilter.excludeAll, ConsumerFilter.IncludeTags(Set("medium"))))
    // #consumerFilters
    destination
  }

  def deserializeEvents()(implicit system: ActorSystem[?]): EventProducerPushDestination = {
    // #deserializeEvents
    val destination =
      EventProducerPushDestination("stream-id", protoDescriptors)
        .withTransformation(
          EventProducerPushDestination.Transformation.identity.registerOrElsePayloadMapper(_.eventOption))
    // #deserializeEvents
    destination
  }

  def consumerTransformation()(implicit system: ActorSystem[?]): EventProducerPushDestination = {
    // #consumerTransformation
    val destination =
      EventProducerPushDestination("stream-id", protoDescriptors)
        .withTransformationForOrigin { (originId, metadata) =>
          EventProducerPushDestination.Transformation.identity
            .registerPersistenceIdMapper(envelope =>
              envelope.persistenceId.replace("originalPrefix", "newPrefix"))
            .registerTagMapper[String](envelope => envelope.tags + s"origin-$originId")
        }
    // #consumerTransformation
    destination
  }

  def consumerInterceptor()(implicit system: ActorSystem[?]): EventProducerPushDestination = {
    // #consumerInterceptor
    val destination =
      EventProducerPushDestination("stream-id", protoDescriptors)
        .withInterceptor { (streamId, metadata) =>
          if (metadata.getText("secret").contains("password")) Future.successful(Done)
          else throw new GrpcServiceException(Status.UNAUTHENTICATED)
        }
    // #consumerInterceptor
    destination
  }

  def producerSetup(context: ActorContext[?]): ActorRef[ProjectionBehavior.Command] = {
    // #producerSetup
    implicit val system: ActorSystem[?] = context.system

    val eventProducer =
      EventProducerPush[String](
        originId = "producer-id",
        eventProducerSource = EventProducerSource(
          "entityTypeName",
          "stream-id",
          EventProducer.Transformation.identity,
          EventProducerSettings(system)),
        GrpcClientSettings.connectToServiceAt("consumer.example.com", 8080))

    val eventSource =
      EventSourcedProvider.eventsBySlices[String](system, R2dbcReadJournal.Identifier, "entityTypeName", 0, 1023)

    val projection = context.spawn(
      ProjectionBehavior(
        R2dbcProjection.atLeastOnceFlow[Offset, EventEnvelope[String]](
          ProjectionId("producer", "0-1023"),
          settings = None,
          sourceProvider = eventSource,
          handler = eventProducer.handler())),
      "producer")
    // #producerSetup
    projection
  }
}
