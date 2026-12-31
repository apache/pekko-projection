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

package org.apache.pekko.projection.grpc.internal

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.Success
import scala.util.control.NonFatal

import com.google.protobuf.any.{ Any => ScalaPbAny }
import com.google.protobuf.timestamp.Timestamp

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.PersistenceId
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.consumer.scaladsl.GrpcReadJournal
import pekko.projection.grpc.internal.proto.EntityIdOffset
import pekko.projection.grpc.internal.proto.Event
import pekko.projection.grpc.internal.proto.ExcludeEntityIds
import pekko.projection.grpc.internal.proto.ExcludeRegexEntityIds
import pekko.projection.grpc.internal.proto.ExcludeTags
import pekko.projection.grpc.internal.proto.FilterCriteria
import pekko.projection.grpc.internal.proto.FilteredEvent
import pekko.projection.grpc.internal.proto.IncludeEntityIds
import pekko.projection.grpc.internal.proto.IncludeRegexEntityIds
import pekko.projection.grpc.internal.proto.IncludeTags
import pekko.projection.grpc.internal.proto.IncludeTopics
import pekko.projection.grpc.internal.proto.Offset
import pekko.projection.grpc.internal.proto.PersistenceIdSeqNr
import pekko.projection.grpc.internal.proto.RemoveExcludeEntityIds
import pekko.projection.grpc.internal.proto.RemoveExcludeRegexEntityIds
import pekko.projection.grpc.internal.proto.RemoveExcludeTags
import pekko.projection.grpc.internal.proto.RemoveIncludeEntityIds
import pekko.projection.grpc.internal.proto.RemoveIncludeRegexEntityIds
import pekko.projection.grpc.internal.proto.RemoveIncludeTags
import pekko.projection.grpc.internal.proto.RemoveIncludeTopics
import pekko.projection.grpc.producer.scaladsl.EventProducer.Transformation

/**
 * INTERNAL API
 *
 * Conversions between envelopes and the protobuf messages, for both the producer and the consumer side.
 */
@InternalApi private[pekko] object ProtobufProtocolConversions {

  private val futureNone: Future[Option[Event]] = Future.successful(None)

  def protoOffset(env: EventEnvelope[?]): Offset = {
    env.offset match {
      case TimestampOffset(timestamp, _, seen) =>
        val protoTimestamp = Timestamp(timestamp)
        val protoSeen =
          if (seen.isEmpty) Nil
          else if (seen.size == 1) {
            val entry = seen.head
            PersistenceIdSeqNr(entry._1, entry._2) :: Nil
          } else {
            seen.iterator.map {
              case (pid, seqNr) =>
                PersistenceIdSeqNr(pid, seqNr)
            }.toSeq
          }
        Offset(Some(protoTimestamp), protoSeen)
      case other =>
        throw new IllegalArgumentException(s"Unexpected offset type [$other]")
    }
  }

  def transformAndEncodeEvent(
      transformation: Transformation,
      env: EventEnvelope[?],
      protoAnySerialization: ProtoAnySerialization)(implicit ec: ExecutionContext): Future[Option[Event]] = {
    if (env.filtered) {
      futureNone
    } else {
      env.eventOption match {
        case Some(_) =>
          val mappedFuture: Future[Option[Any]] = transformation(env.asInstanceOf[EventEnvelope[Any]])
          def toEvent(transformedEvent: Any): Event = {
            val protoEvent = protoAnySerialization.serialize(transformedEvent)
            val metadata = env.eventMetadata.map(protoAnySerialization.serialize)
            Event(
              persistenceId = env.persistenceId,
              seqNr = env.sequenceNr,
              slice = env.slice,
              offset = Some(protoOffset(env)),
              payload = Some(protoEvent),
              metadata = metadata,
              source = env.source,
              tags = if (env.tags.isEmpty) Nil else env.tags.toSeq)
          }
          mappedFuture.value match {
            case Some(Success(Some(transformedEvent))) =>
              try Future.successful(Some(toEvent(transformedEvent)))
              catch { case NonFatal(e) => Future.failed(e) }
            case Some(Success(None)) => futureNone
            case _                   => mappedFuture.map(_.map(toEvent))
          }

        case None =>
          // Events from backtracking are lazily loaded via `loadEvent` if needed.
          // Transformation and filter is done via `loadEvent` in that case.
          try {
            Future.successful(
              Some(
                Event(
                  persistenceId = env.persistenceId,
                  seqNr = env.sequenceNr,
                  slice = env.slice,
                  offset = Some(protoOffset(env)),
                  payload = None,
                  source = env.source,
                  tags = if (env.tags.isEmpty) Nil else env.tags.toSeq)))
          } catch { case NonFatal(e) => Future.failed(e) }
      }
    }
  }

  def toProtoFilterCriteria(criteria: Seq[ConsumerFilter.FilterCriteria]): Seq[FilterCriteria] = {
    criteria.map {
      case ConsumerFilter.ExcludeTags(tags) =>
        FilterCriteria(FilterCriteria.Message.ExcludeTags(ExcludeTags(tags.toVector)))
      case ConsumerFilter.RemoveExcludeTags(tags) =>
        FilterCriteria(FilterCriteria.Message.RemoveExcludeTags(RemoveExcludeTags(tags.toVector)))
      case ConsumerFilter.IncludeTags(tags) =>
        FilterCriteria(FilterCriteria.Message.IncludeTags(IncludeTags(tags.toVector)))
      case ConsumerFilter.RemoveIncludeTags(tags) =>
        FilterCriteria(FilterCriteria.Message.RemoveIncludeTags(RemoveIncludeTags(tags.toVector)))
      case ConsumerFilter.IncludeTopics(expressions) =>
        FilterCriteria(FilterCriteria.Message.IncludeTopics(IncludeTopics(expressions.toVector)))
      case ConsumerFilter.RemoveIncludeTopics(expressions) =>
        FilterCriteria(FilterCriteria.Message.RemoveIncludeTopics(RemoveIncludeTopics(expressions.toVector)))
      case ConsumerFilter.IncludeEntityIds(entityOffsets) =>
        FilterCriteria(FilterCriteria.Message.IncludeEntityIds(IncludeEntityIds(entityOffsets.map {
          case ConsumerFilter.EntityIdOffset(entityId, seqNr) => EntityIdOffset(entityId, seqNr)
        }.toVector)))
      case ConsumerFilter.RemoveIncludeEntityIds(entityIds) =>
        FilterCriteria(FilterCriteria.Message.RemoveIncludeEntityIds(RemoveIncludeEntityIds(entityIds.toVector)))
      case ConsumerFilter.ExcludeEntityIds(entityIds) =>
        FilterCriteria(FilterCriteria.Message.ExcludeEntityIds(ExcludeEntityIds(entityIds.toVector)))
      case ConsumerFilter.RemoveExcludeEntityIds(entityIds) =>
        FilterCriteria(FilterCriteria.Message.RemoveExcludeEntityIds(RemoveExcludeEntityIds(entityIds.toVector)))
      case ConsumerFilter.ExcludeRegexEntityIds(matching) =>
        FilterCriteria(FilterCriteria.Message.ExcludeMatchingEntityIds(ExcludeRegexEntityIds(matching.toVector)))
      case ConsumerFilter.IncludeRegexEntityIds(matching) =>
        FilterCriteria(FilterCriteria.Message.IncludeMatchingEntityIds(IncludeRegexEntityIds(matching.toVector)))
      case ConsumerFilter.RemoveExcludeRegexEntityIds(matching) =>
        FilterCriteria(
          FilterCriteria.Message.RemoveExcludeMatchingEntityIds(RemoveExcludeRegexEntityIds(matching.toVector)))
      case ConsumerFilter.RemoveIncludeRegexEntityIds(matching) =>
        FilterCriteria(
          FilterCriteria.Message.RemoveIncludeMatchingEntityIds(RemoveIncludeRegexEntityIds(matching.toVector)))
    }
  }

  def eventToEnvelope[Evt](event: Event, protoAnySerialization: ProtoAnySerialization): EventEnvelope[Evt] =
    toEnvelope[Evt](event, protoAnySerialization.deserialize(_), protoAnySerialization)

  /**
   * The event in the envelope is a `SerializedEvent`, unless it has to be deserialized to know how
   * it would be serialized.
   */
  def eventToSerializedEventEnvelope(
      event: Event,
      protoAnySerialization: ProtoAnySerialization): EventEnvelope[Any] =
    toEnvelope[Any](
      event,
      payload => protoAnySerialization.toSerializedEvent(payload).getOrElse(protoAnySerialization.deserialize(payload)),
      protoAnySerialization)

  private def toEnvelope[Evt](
      event: Event,
      toPayload: ScalaPbAny => Any,
      protoAnySerialization: ProtoAnySerialization): EventEnvelope[Evt] = {
    val eventOffset = GrpcReadJournal.timestampOffset(event.offset.get, event.persistenceId, event.seqNr)
    val evt = event.payload.map(toPayload(_).asInstanceOf[Evt])

    val metadata: Option[Any] = event.metadata.map(protoAnySerialization.deserialize)

    new EventEnvelope(
      eventOffset,
      event.persistenceId,
      event.seqNr,
      evt,
      eventOffset.timestamp.toEpochMilli,
      eventMetadata = metadata,
      PersistenceId.extractEntityType(event.persistenceId),
      event.slice,
      filtered = false,
      source = event.source,
      tags = event.tags.toSet)
  }

  def filteredEventToEnvelope[Evt](filteredEvent: FilteredEvent, entityType: String): EventEnvelope[Evt] = {
    val eventOffset =
      GrpcReadJournal.timestampOffset(filteredEvent.offset.get, filteredEvent.persistenceId, filteredEvent.seqNr)
    new EventEnvelope(
      eventOffset,
      filteredEvent.persistenceId,
      filteredEvent.seqNr,
      None,
      eventOffset.timestamp.toEpochMilli,
      eventMetadata = None,
      entityType,
      filteredEvent.slice,
      filtered = true,
      source = filteredEvent.source)
  }

}
