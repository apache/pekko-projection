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

import io.grpc.Status

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.AskPattern._
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.annotation.InternalApi
import pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import pekko.cluster.sharding.typed.scaladsl.EntityRef
import pekko.grpc.GrpcServiceException
import pekko.grpc.scaladsl.Metadata
import pekko.persistence.FilteredPayload
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.PublishedEvent
import pekko.persistence.typed.ReplicationId
import pekko.persistence.typed.internal.EventWriter
import pekko.persistence.typed.internal.EventWriterExtension
import pekko.persistence.typed.internal.PublishedEventImpl
import pekko.persistence.typed.internal.ReplicatedEventMetadata
import pekko.persistence.typed.internal.ReplicatedPublishedEventMetaData
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination
import pekko.projection.grpc.internal.proto.ConsumeEventIn
import pekko.projection.grpc.internal.proto.ConsumeEventOut
import pekko.projection.grpc.internal.proto.ConsumerEventAck
import pekko.projection.grpc.internal.proto.ConsumerEventInit
import pekko.projection.grpc.internal.proto.ConsumerEventStart
import pekko.projection.grpc.internal.proto.EventConsumerServicePowerApi
import pekko.projection.grpc.internal.proto.ReplicaInfo
import pekko.projection.grpc.replication.scaladsl.ReplicationSettings
import pekko.stream.ActorAttributes
import pekko.stream.Supervision
import pekko.stream.scaladsl.Source
import pekko.util.Timeout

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

  /**
   * @param store stores the event in the journal, or for Replicated Event Sourcing sends it to the entity
   */
  private final case class Destination(
      settings: EventProducerPushDestination,
      store: (ConsumerEventInit, EventEnvelope[Any]) => Future[Any])
}

/**
 * INTERNAL API
 *
 * gRPC push protocol service for the consuming side. Events are stored with the `EventWriter`, and acknowledged
 * when they have been stored. Events of a destination for Replicated Event Sourcing are instead sent to the
 * replicated entities, and acknowledged when the entity has replied.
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

  // only needed, and only available in a cluster, when there is a destination for Replicated Event Sourcing
  private lazy val sharding = ClusterSharding(system)

  private val destinationPerStreamId: Map[String, Destination] =
    destinations.iterator.map { d =>
      val store: (ConsumerEventInit, EventEnvelope[Any]) => Future[Any] = d.replicationSettings match {
        case Some(replicationSettings) =>
          sendToReplicatedEntity(replicationSettings, _, _)
        case None =>
          val eventWriter = EventWriterExtension(system).writerForJournal(d.journalPluginId)
          storeInJournal(d, eventWriter, _, _)
      }
      d.acceptedStreamId -> Destination(d, store)
    }.toMap

  log.info(
    "Event push consumer service created, accepting stream ids [{}]",
    destinationPerStreamId.valuesIterator
      .map(d =>
        d.settings.acceptedStreamId + (if (d.settings.replicationSettings.isDefined) " (replicated entity)" else ""))
      .mkString(", "))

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
        ConsumerEventStart(
          ProtobufProtocolConversions.toProtoFilterCriteria(destination.settings.filters),
          // the producer needs it for the origin filter, to not push events that this replica already has
          destination.settings.replicationSettings.map(rs =>
            ReplicaInfo(rs.selfReplicaId.id, rs.otherReplicas.toSeq.map(_.replicaId.id))))))

    // Without a transformation the event is only stored, and the journal can do that with the serialized event.
    // A replicated entity needs the deserialized event, because it's passed to the event handler.
    val deserializeEvents =
      destination.settings.replicationSettings.isDefined ||
      (transformation ne EventProducerPushDestination.Transformation.identity)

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
          destination.store(init, envelope).map(_ => ack)(ExecutionContext.parasitic)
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

  private def storeInJournal(
      destination: EventProducerPushDestination,
      eventWriter: ActorRef[EventWriter.Command],
      init: ConsumerEventInit,
      envelope: EventEnvelope[Any]): Future[EventWriter.WriteAck] = {
    log.traceN(
      "Storing {}event persistenceId [{}] with seqNr [{}] from [{}]",
      if (envelope.eventOption.isEmpty) "filtered " else "",
      envelope.persistenceId,
      envelope.sequenceNr,
      init.originId)

    val result = eventWriter.askWithStatus[EventWriter.WriteAck](replyTo =>
      EventWriter.Write(
        persistenceId = envelope.persistenceId,
        sequenceNumber = envelope.sequenceNr,
        event = envelope.eventOption.getOrElse(FilteredPayload),
        isSnapshotEvent = envelope.source == SourceSnapshot,
        fillSequenceNumberGaps = init.fillSequenceNumberGaps,
        metadata = envelope.eventMetadata,
        tags = envelope.tags,
        replyTo = replyTo))(destination.settings.journalWriteTimeout, system.scheduler)

    result.failed.foreach { ex =>
      log.warn(
        s"Failing event push stream from [${init.originId}] for stream id [${init.streamId}], could not store event " +
        s"of persistenceId [${envelope.persistenceId}] with seqNr [${envelope.sequenceNr}]",
        ex)
    }
    result
  }

  /**
   * Replicated Event Sourcing from the edge: the event is sent to the entity in this replica, in the same way as the
   * events that this replica consumes from other replicas.
   */
  private def sendToReplicatedEntity(
      replicationSettings: ReplicationSettings[?],
      init: ConsumerEventInit,
      envelope: EventEnvelope[Any]): Future[Any] =
    if (envelope.filtered) {
      log.trace2(
        "Ignoring filtered event persistenceId [{}] with seqNr [{}]",
        envelope.persistenceId,
        envelope.sequenceNr)
      Future.successful(Done)
    } else {
      envelope.eventMetadata match {
        case Some(replicatedEventMetadata: ReplicatedEventMetadata) =>
          if (init.fillSequenceNumberGaps)
            throw new GrpcServiceException(
              Status.INVALID_ARGUMENT.withDescription(
                "fillSequenceNumberGaps can't be used for Replicated Event Sourcing, " +
                s"stream id [${init.streamId}] from [${init.originId}]"))

          val replicationId = ReplicationId.fromString(envelope.persistenceId)
          val destinationReplicaId = replicationId.withReplica(replicationSettings.selfReplicaId)
          val entityRef = sharding
            .entityRefFor(replicationSettings.entityTypeKey, destinationReplicaId.entityId)
            .asInstanceOf[EntityRef[PublishedEvent]]
          implicit val timeout: Timeout = replicationSettings.entityEventReplicationTimeout
          val ask = { () =>
            log.trace2(
              "Passing event persistenceId [{}] with seqNr [{}] to replicated entity",
              envelope.persistenceId,
              envelope.sequenceNr)
            entityRef.ask[Done](replyTo =>
              PublishedEventImpl(
                replicationId.persistenceId,
                replicatedEventMetadata.originSequenceNr,
                envelope.event,
                envelope.timestamp,
                Some(
                  new ReplicatedPublishedEventMetaData(
                    replicatedEventMetadata.originReplica,
                    replicatedEventMetadata.version)),
                Some(replyTo)))
          }

          // try a few times before the stream is failed, which makes the producer reconnect
          val result = pekko.pattern.retry(
            ask,
            replicationSettings.edgeReplicationDeliveryRetries,
            replicationSettings.edgeReplicationDeliveryMinBackoff,
            replicationSettings.edgeReplicationDeliveryMaxBackoff,
            0.2d)(ec, system.classicSystem.scheduler)

          result.failed.foreach { ex =>
            log.warn(
              s"Failing replication stream from [${init.originId}] for stream id [${init.streamId}], could not " +
              s"deliver event of persistenceId [${envelope.persistenceId}] with seqNr [${envelope.sequenceNr}], " +
              s"originating from replica [${replicatedEventMetadata.originReplica.id}]",
              ex)
          }
          result

        case unexpected =>
          throw new GrpcServiceException(
            Status.INVALID_ARGUMENT.withDescription(
              s"Unexpected event metadata [${unexpected.map(_.getClass.getName).getOrElse("none")}] for " +
              s"persistenceId [${envelope.persistenceId}] with seqNr [${envelope.sequenceNr}], " +
              "is the producer really a Replicated Event Sourced entity?"))
      }
    }
}
