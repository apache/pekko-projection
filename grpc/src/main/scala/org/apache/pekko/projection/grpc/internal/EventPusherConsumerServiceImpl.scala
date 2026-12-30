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

package org.apache.pekko.projection.grpc.internal

import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.AskPattern._
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.annotation.InternalApi
import pekko.grpc.GrpcServiceException
import pekko.grpc.scaladsl.Metadata
import pekko.persistence.FilteredPayload
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.internal.EventWriter
import pekko.persistence.typed.internal.EventWriterExtension
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination
import pekko.projection.grpc.internal.proto.ConsumeEventIn
import pekko.projection.grpc.internal.proto.ConsumeEventOut
import pekko.projection.grpc.internal.proto.ConsumerEventAck
import pekko.projection.grpc.internal.proto.ConsumerEventInit
import pekko.projection.grpc.internal.proto.ConsumerEventStart
import pekko.projection.grpc.internal.proto.EventConsumerServicePowerApi
import pekko.stream.ActorAttributes
import pekko.stream.Supervision
import pekko.stream.scaladsl.Source
import io.grpc.Status
import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object EventPusherConsumerServiceImpl {
  private val log = LoggerFactory.getLogger(classOf[EventPusherConsumerServiceImpl])

  // See org.apache.pekko.persistence.r2dbc.internal.EnvelopeOrigin, but there is no dependency
  // to pekko-persistence-r2dbc here
  private val SourceSnapshot = "SN"

  private final case class Destination(
      settings: EventProducerPushDestination,
      eventWriter: ActorRef[EventWriter.Command])
}

/**
 * INTERNAL API
 *
 * gRPC push protocol service for the consuming side. Events are stored with the `EventWriter`, and acknowledged
 * when they have been stored.
 */
@InternalApi
private[pekko] class EventPusherConsumerServiceImpl(
    destinations: Set[EventProducerPushDestination],
    preferProtobuf: ProtoAnySerialization.Prefer)(implicit system: ActorSystem[?])
    extends EventConsumerServicePowerApi {
  import EventPusherConsumerServiceImpl._

  require(destinations.nonEmpty, "At least one EventProducerPushDestination must be defined")
  require(
    destinations.map(_.acceptedStreamId).size == destinations.size,
    "EventProducerPushDestination set contains duplicate stream id, each stream id must be unique, " +
    s"all stream ids: [${destinations.toSeq.map(_.acceptedStreamId).sorted.mkString(", ")}]")

  private implicit val ec: ExecutionContext = system.executionContext

  private val protoAnySerialization =
    new ProtoAnySerialization(system, destinations.flatMap(_.protobufDescriptors).toVector, preferProtobuf)

  private val destinationPerStreamId: Map[String, Destination] =
    destinations.iterator.map { d =>
      d.acceptedStreamId -> Destination(d, EventWriterExtension(system).writerForJournal(d.journalPluginId))
    }.toMap

  log.info("Event push consumer service created, accepting stream ids [{}]",
    destinationPerStreamId.keysIterator.mkString(", "))

  override def consumeEvent(in: Source[ConsumeEventIn, NotUsed], metadata: Metadata): Source[ConsumeEventOut, NotUsed] =
    in.prefixAndTail(1).flatMapConcat {
      case (Seq(ConsumeEventIn(ConsumeEventIn.Message.Init(init), _)), events) =>
        val destination = destinationPerStreamId.getOrElse(
          init.streamId, {
            log.debug2(
              "Event producer [{}] wanted to push events for stream id [{}], which is not accepted",
              init.originId,
              init.streamId)
            throw new GrpcServiceException(
              Status.PERMISSION_DENIED.withDescription(
                s"Events for stream id [${init.streamId}] not accepted by this consumer"))
          })

        // nothing is sent to the producer, not even the filters, before the interceptor has accepted it
        Source.futureSource(intercept(destination.settings, metadata).map(_ =>
          storeEvents(init, destination, metadata, events)))

      case (Seq(), _) =>
        log.debug("Event push stream closed before init.")
        Source.empty

      case _ =>
        throw new GrpcServiceException(
          Status.INVALID_ARGUMENT.withDescription("The first message must be an init message"))
    }

  private def intercept(destination: EventProducerPushDestination, metadata: Metadata): Future[Done] =
    destination.interceptor match {
      case Some(interceptor) => interceptor.intercept(destination.acceptedStreamId, metadata)
      case None              => Future.successful(Done)
    }

  private def storeEvents(
      init: ConsumerEventInit,
      destination: Destination,
      metadata: Metadata,
      in: Source[ConsumeEventIn, NotUsed]): Source[ConsumeEventOut, NotUsed] = {
    val transformation = destination.settings.transformationForOrigin(init.originId, metadata)
    log.info2("Event push stream from [{}] for stream id [{}] started", init.originId, init.streamId)

    val start = ConsumeEventOut(
      ConsumeEventOut.Message.Start(
        ConsumerEventStart(ProtobufProtocolConversions.toProtoFilterCriteria(destination.settings.filters))))

    // Without a transformation the event is only stored, and the journal can do that with the serialized event.
    val deserializeEvents = transformation ne EventProducerPushDestination.Transformation.identity

    val acks = in
      .mapConcat(toEnvelope(_, deserializeEvents).toList)
      .map { original =>
        // ack must use the original persistence id
        val ack = ConsumerEventAck(original.persistenceId, original.sequenceNr)
        (transformation(original), ConsumeEventOut(ConsumeEventOut.Message.Ack(ack)))
      }
      // One at a time for each persistence id, and emitted in the same order as received.
      .mapAsyncPartitioned(destination.settings.settings.parallelism)(_._1.persistenceId) {
        case ((envelope, ack), _) =>
          store(init, destination, envelope).map(_ => ack)(ExecutionContext.parasitic)
      }
      // Resuming would drop an event that was not stored, and following events would be acknowledged.
      .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))

    Source.single(start).concat(acks)
  }

  private def toEnvelope(in: ConsumeEventIn, deserializeEvents: Boolean): Option[EventEnvelope[Any]] =
    in.message match {
      case ConsumeEventIn.Message.Event(event) =>
        if (event.payload.isEmpty)
          // would otherwise be stored as filtered
          throw new GrpcServiceException(
            Status.INVALID_ARGUMENT.withDescription(
              s"Event of persistenceId [${event.persistenceId}] with seqNr [${event.seqNr}] has no payload"))
        Some(
          if (deserializeEvents) ProtobufProtocolConversions.eventToEnvelope[Any](event, protoAnySerialization)
          else ProtobufProtocolConversions.eventToSerializedEventEnvelope(event, protoAnySerialization))
      case ConsumeEventIn.Message.FilteredEvent(filtered) =>
        Some(
          ProtobufProtocolConversions
            .filteredEventToEnvelope[Any](filtered, PersistenceId.extractEntityType(filtered.persistenceId)))
      case ConsumeEventIn.Message.KeepAlive(_) =>
        None
      case other =>
        throw new GrpcServiceException(
          Status.INVALID_ARGUMENT.withDescription(s"Unexpected message [${other.getClass.getSimpleName}]"))
    }

  private def store(
      init: ConsumerEventInit,
      destination: Destination,
      envelope: EventEnvelope[Any]): Future[EventWriter.WriteAck] = {
    log.traceN(
      "Storing {}event persistenceId [{}] with seqNr [{}] from [{}]",
      if (envelope.eventOption.isEmpty) "filtered " else "",
      envelope.persistenceId,
      envelope.sequenceNr,
      init.originId)

    val result = destination.eventWriter.askWithStatus[EventWriter.WriteAck](replyTo =>
      EventWriter.Write(
        persistenceId = envelope.persistenceId,
        sequenceNumber = envelope.sequenceNr,
        event = envelope.eventOption.getOrElse(FilteredPayload),
        isSnapshotEvent = envelope.source == SourceSnapshot,
        fillSequenceNumberGaps = init.fillSequenceNumberGaps,
        metadata = envelope.eventMetadata,
        tags = envelope.tags,
        replyTo = replyTo))(destination.settings.settings.journalWriteTimeout, system.scheduler)

    result.failed.foreach { ex =>
      log.warn(
        s"Failing event push stream from [${init.originId}] for stream id [${init.streamId}], could not store event " +
        s"of persistenceId [${envelope.persistenceId}] with seqNr [${envelope.sequenceNr}]",
        ex)
    }
    result
  }
}
