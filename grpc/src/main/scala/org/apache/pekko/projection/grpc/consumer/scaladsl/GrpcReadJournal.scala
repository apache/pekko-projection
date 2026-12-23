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

package org.apache.pekko.projection.grpc.consumer.scaladsl

import java.time.Instant
import java.util.concurrent.TimeUnit

import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.ClassicActorSystemProvider
import pekko.actor.ExtendedActorSystem
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.actor.typed.scaladsl.adapter._
import pekko.annotation.ApiMayChange
import pekko.annotation.InternalApi
import pekko.grpc.GrpcClientSettings
import pekko.grpc.GrpcServiceException
import pekko.grpc.scaladsl.BytesEntry
import pekko.grpc.scaladsl.SingleResponseRequestBuilder
import pekko.grpc.scaladsl.StreamResponseRequestBuilder
import pekko.grpc.scaladsl.StringEntry
import pekko.persistence.Persistence
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.scaladsl._
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.EventTimestampQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceQuery
import pekko.persistence.query.typed.scaladsl.LoadEventQuery
import pekko.persistence.typed.PersistenceId
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.consumer.GrpcQuerySettings
import pekko.projection.grpc.consumer.scaladsl
import pekko.projection.grpc.consumer.scaladsl.GrpcReadJournal.withChannelBuilderOverrides
import pekko.projection.grpc.internal.ConnectionException
import pekko.projection.grpc.internal.ProtoAnySerialization
import pekko.projection.grpc.internal.proto
import pekko.projection.grpc.internal.proto.EntityIdOffset
import pekko.projection.grpc.internal.proto.Event
import pekko.projection.grpc.internal.proto.EventProducerServiceClient
import pekko.projection.grpc.internal.proto.EventTimestampRequest
import pekko.projection.grpc.internal.proto.ExcludeEntityIds
import pekko.projection.grpc.internal.proto.ExcludeRegexEntityIds
import pekko.projection.grpc.internal.proto.ExcludeTags
import pekko.projection.grpc.internal.proto.FilterCriteria
import pekko.projection.grpc.internal.proto.FilterReq
import pekko.projection.grpc.internal.proto.FilteredEvent
import pekko.projection.grpc.internal.proto.IncludeEntityIds
import pekko.projection.grpc.internal.proto.IncludeRegexEntityIds
import pekko.projection.grpc.internal.proto.IncludeTags
import pekko.projection.grpc.internal.proto.IncludeTopics
import pekko.projection.grpc.internal.proto.InitReq
import pekko.projection.grpc.internal.proto.LoadEventRequest
import pekko.projection.grpc.internal.proto.LoadEventResponse
import pekko.projection.grpc.internal.proto.PersistenceIdSeqNr
import pekko.projection.grpc.internal.proto.RemoveExcludeEntityIds
import pekko.projection.grpc.internal.proto.RemoveExcludeRegexEntityIds
import pekko.projection.grpc.internal.proto.RemoveExcludeTags
import pekko.projection.grpc.internal.proto.RemoveIncludeEntityIds
import pekko.projection.grpc.internal.proto.RemoveIncludeRegexEntityIds
import pekko.projection.grpc.internal.proto.RemoveIncludeTags
import pekko.projection.grpc.internal.proto.RemoveIncludeTopics
import pekko.projection.grpc.internal.proto.ReplayReq
import pekko.projection.grpc.internal.proto.StreamIn
import pekko.projection.grpc.internal.proto.StreamOut
import pekko.projection.internal.CanTriggerReplay
import pekko.stream.OverflowStrategy
import pekko.stream.scaladsl.Source
import pekko.util.Timeout
import com.google.protobuf.Descriptors
import com.google.protobuf.timestamp.Timestamp
import com.typesafe.config.Config
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder
import org.slf4j.Logger
import org.slf4j.LoggerFactory

@ApiMayChange
object GrpcReadJournal {
  val Identifier = "pekko.projection.grpc.consumer"

  private val log: Logger =
    LoggerFactory.getLogger(classOf[GrpcReadJournal])

  /**
   * INTERNAL API
   */
  @InternalApi private[grpc] def timestampOffset(
      protoOffset: org.apache.pekko.projection.grpc.internal.proto.Offset): TimestampOffset = {
    val timestamp = protoOffset.timestamp.get.asJavaInstant
    val seen = protoOffset.seen.map {
      case PersistenceIdSeqNr(pid, seqNr, _) =>
        pid -> seqNr
    }.toMap
    TimestampOffset(timestamp, seen)
  }

  /**
   * INTERNAL API: The `seen` of the protocol offset is optional. If empty it is assumed
   * to be the persistenceId -> seqNr of the enclosing `Event` or `FilteredEvent`.
   */
  @InternalApi private[grpc] def timestampOffset(
      protoOffset: org.apache.pekko.projection.grpc.internal.proto.Offset,
      persistenceId: String,
      seqNr: Long): TimestampOffset =
    if (protoOffset.seen.isEmpty)
      TimestampOffset(protoOffset.timestamp.get.asJavaInstant, Map(persistenceId -> seqNr))
    else
      timestampOffset(protoOffset)

  /**
   * Construct a gRPC read journal from configuration `pekko.projection.grpc.consumer`. The `stream-id` must
   * be defined in the configuration.
   *
   * Configuration from `pekko.projection.grpc.consumer.client` will be used to connect to the remote producer.
   *
   * Note that the `protobufDescriptors` is a list of the `javaDescriptor` for the used protobuf messages. It is
   * defined in the ScalaPB generated `Proto` companion object.
   */
  def apply(protobufDescriptors: Seq[Descriptors.FileDescriptor])(
      implicit system: ClassicActorSystemProvider): GrpcReadJournal =
    apply(GrpcQuerySettings(system), protobufDescriptors)

  /**
   * Construct a gRPC read journal for the given settings.
   *
   * Configuration from `pekko.projection.grpc.consumer.client` will be used to connect to the remote producer.
   *
   * Note that the `protobufDescriptors` is a list of the `javaDescriptor` for the used protobuf messages. It is
   * defined in the ScalaPB generated `Proto` companion object.
   */
  def apply(settings: GrpcQuerySettings, protobufDescriptors: Seq[Descriptors.FileDescriptor])(
      implicit system: ClassicActorSystemProvider): GrpcReadJournal =
    apply(
      settings,
      GrpcClientSettings.fromConfig(system.classicSystem.settings.config.getConfig(Identifier + ".client")),
      protobufDescriptors)

  /**
   * Construct a gRPC read journal for the given settings and explicit `GrpcClientSettings` to control
   * how to reach the Pekko Projection gRPC producer service (host, port etc).
   *
   * Note that the `protobufDescriptors` is a list of the `javaDescriptor` for the used protobuf messages. It is
   * defined in the ScalaPB generated `Proto` companion object.
   */
  def apply(
      settings: GrpcQuerySettings,
      clientSettings: GrpcClientSettings,
      protobufDescriptors: Seq[Descriptors.FileDescriptor])(
      implicit system: ClassicActorSystemProvider): GrpcReadJournal =
    apply(settings, clientSettings, protobufDescriptors, ProtoAnySerialization.Prefer.Scala)

  /**
   * INTERNAL API
   */
  @InternalApi private[pekko] def apply(
      settings: GrpcQuerySettings,
      clientSettings: GrpcClientSettings,
      protobufDescriptors: Seq[Descriptors.FileDescriptor],
      protobufPrefer: ProtoAnySerialization.Prefer)(implicit system: ClassicActorSystemProvider): GrpcReadJournal = {

    // FIXME issue #702 This probably means that one GrpcReadJournal instance is created for each Projection instance,
    // and therefore one grpc client for each. Is that fine or should the client be shared for same clientSettings?

    val protoAnySerialization =
      new ProtoAnySerialization(system.classicSystem.toTyped, protobufDescriptors, protobufPrefer)

    new scaladsl.GrpcReadJournal(
      system.classicSystem.asInstanceOf[ExtendedActorSystem],
      settings,
      withChannelBuilderOverrides(clientSettings),
      protoAnySerialization)
  }

  private def withChannelBuilderOverrides(clientSettings: GrpcClientSettings): GrpcClientSettings = {
    // compose with potential user overrides to allow overriding our defaults
    clientSettings.withChannelBuilderOverrides(channelBuilderOverrides.andThen(clientSettings.channelBuilderOverrides))
  }

  private def channelBuilderOverrides: NettyChannelBuilder => NettyChannelBuilder =
    _.keepAliveWithoutCalls(true)
      .keepAliveTime(10, TimeUnit.SECONDS)
      .keepAliveTimeout(5, TimeUnit.SECONDS)

}

@ApiMayChange
final class GrpcReadJournal private (
    system: ExtendedActorSystem,
    settings: GrpcQuerySettings,
    clientSettings: GrpcClientSettings,
    protoAnySerialization: ProtoAnySerialization)
    extends ReadJournal
    with EventsBySliceQuery
    with EventTimestampQuery
    with LoadEventQuery
    with CanTriggerReplay {
  import GrpcReadJournal.log

  // When created as delegate in javadsl from `GrpcReadJournalProvider`.
  private[pekko] def this(
      system: ExtendedActorSystem,
      config: Config,
      cfgPath: String,
      protoAnyPrefer: ProtoAnySerialization.Prefer) =
    this(
      system,
      GrpcQuerySettings(config),
      withChannelBuilderOverrides(GrpcClientSettings.fromConfig(config.getConfig("client"))(system)),
      new ProtoAnySerialization(system.toTyped, descriptors = Nil, protoAnyPrefer))

  // When created from `GrpcReadJournalProvider`.
  def this(system: ExtendedActorSystem, config: Config, cfgPath: String) =
    this(system, config, cfgPath, ProtoAnySerialization.Prefer.Scala)

  private implicit val typedSystem: pekko.actor.typed.ActorSystem[?] = system.toTyped
  private val persistenceExt = Persistence(system)

  lazy val consumerFilter = ConsumerFilter(typedSystem)

  private val client = EventProducerServiceClient(clientSettings)
  private val additionalRequestHeaders = settings.additionalRequestMetadata match {
    case Some(meta) => meta.asList
    case None       => Seq.empty
  }

  @InternalApi
  private[pekko] override def triggerReplay(persistenceId: String, fromSeqNr: Long): Unit = {
    consumerFilter.ref ! ConsumerFilter.Replay(
      streamId,
      Set(ConsumerFilter.PersistenceIdOffset(persistenceId, fromSeqNr)))
  }

  private def addRequestHeaders[Req, Res](
      builder: StreamResponseRequestBuilder[Req, Res]): StreamResponseRequestBuilder[Req, Res] =
    additionalRequestHeaders.foldLeft(builder) {
      case (acc, (key, StringEntry(str)))  => acc.addHeader(key, str)
      case (acc, (key, BytesEntry(bytes))) => acc.addHeader(key, bytes)
    }

  private def addRequestHeaders[Req, Res](
      builder: SingleResponseRequestBuilder[Req, Res]): SingleResponseRequestBuilder[Req, Res] =
    additionalRequestHeaders.foldLeft(builder) {
      case (acc, (key, StringEntry(str)))  => acc.addHeader(key, str)
      case (acc, (key, BytesEntry(bytes))) => acc.addHeader(key, bytes)
    }

  override def sliceForPersistenceId(persistenceId: String): Int =
    persistenceExt.sliceForPersistenceId(persistenceId)

  override def sliceRanges(numberOfRanges: Int): Seq[Range] =
    persistenceExt.sliceRanges(numberOfRanges)

  /**
   * The identifier of the stream to consume, which is exposed by the producing/publishing side.
   * It is defined in the [[GrpcQuerySettings]].
   */
  def streamId: String =
    settings.streamId

  /**
   * Query events for given slices. A slice is deterministically defined based on the persistence id. The purpose is to
   * evenly distribute all persistence ids over the slices.
   *
   * The consumer can keep track of its current position in the event stream by storing the `offset` and restart the
   * query from a given `offset` after a crash/restart.
   *
   * The supported offset is `TimestampOffset` and `Offset.noOffset`.
   *
   * The timestamp is based on the database `transaction_timestamp()` when the event was stored.
   * `transaction_timestamp()` is the time when the transaction started, not when it was committed. This means that a
   * "later" event may be visible first and when retrieving events after the previously seen timestamp we may miss some
   * events. In distributed SQL databases there can also be clock skews for the database timestamps. For that reason it
   * will perform additional backtracking queries to catch missed events. Events from backtracking will typically be
   * duplicates of previously emitted events. It's the responsibility of the consumer to filter duplicates and make sure
   * that events are processed in exact sequence number order for each persistence id. Such deduplication is provided by
   * the R2DBC Projection.
   *
   * Events emitted by the backtracking don't contain the event payload (`EventBySliceEnvelope.event` is None) and the
   * consumer can load the full `EventBySliceEnvelope` with [[GrpcReadJournal.loadEnvelope]].
   *
   * The events will be emitted in the timestamp order with the caveat of duplicate events as described above. Events
   * with the same timestamp are ordered by sequence number.
   *
   * The stream is not completed when it reaches the end of the currently stored events, but it continues to push new
   * events when new events are persisted.
   */
  override def eventsBySlices[Evt](
      // note that this is actually the producer side defined stream_id
      // not the normal entity type which is internal to the producing side
      streamId: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[EventEnvelope[Evt], NotUsed] = {
    require(streamId == settings.streamId, s"Stream id mismatch, was [$streamId], expected [${settings.streamId}]")
    log.debugN(
      "Starting eventsBySlices stream from [{}] [{}], slices [{} - {}], offset [{}]",
      clientSettings.serviceName,
      streamId,
      minSlice,
      maxSlice,
      offset match {
        case t: TimestampOffset => t.timestamp
        case _                  => offset
      })

    def sliceHandledByThisStream(pid: String): Boolean = {
      val slice = persistenceExt.sliceForPersistenceId(pid)
      minSlice <= slice && slice <= maxSlice
    }

    val protoOffset =
      offset match {
        case o: TimestampOffset =>
          val protoTimestamp = Timestamp(o.timestamp)
          val protoSeen = o.seen.iterator.map {
            case (pid, seqNr) =>
              PersistenceIdSeqNr(pid, seqNr)
          }.toSeq
          Some(proto.Offset(Some(protoTimestamp), protoSeen))
        case NoOffset =>
          None
        case _ =>
          throw new IllegalArgumentException(s"Expected TimestampOffset or NoOffset, but got [$offset]")
      }

    def inReqSource(initCriteria: Seq[ConsumerFilter.FilterCriteria]): Source[StreamIn, NotUsed] =
      Source
        .actorRef[ConsumerFilter.SubscriberCommand](
          completionMatcher = PartialFunction.empty,
          failureMatcher = PartialFunction.empty,
          bufferSize = 1024,
          OverflowStrategy.fail)
        .collect {
          case ConsumerFilter.UpdateFilter(`streamId`, criteria) =>
            val protoCriteria = toProtoFilterCriteria(criteria)
            if (log.isDebugEnabled)
              log.debug2("{}: Filter updated [{}]", streamId, criteria.mkString(", "))
            StreamIn(StreamIn.Message.Filter(FilterReq(protoCriteria)))

          case ConsumerFilter.Replay(`streamId`, persistenceIdOffsets) =>
            val protoPersistenceIdOffsets = persistenceIdOffsets.collect {
              case ConsumerFilter.PersistenceIdOffset(pid, seqNr) if sliceHandledByThisStream(pid) =>
                PersistenceIdSeqNr(pid, seqNr)
            }.toVector

            if (log.isDebugEnabled() && protoPersistenceIdOffsets.nonEmpty)
              log.debug2(
                "{}: Replay triggered for [{}]",
                streamId,
                protoPersistenceIdOffsets.map(offset => offset.persistenceId -> offset.seqNr).mkString(", "))

            StreamIn(StreamIn.Message.Replay(ReplayReq(protoPersistenceIdOffsets)))
        }
        .mapMaterializedValue { ref =>
          consumerFilter.ref ! ConsumerFilter.Subscribe(streamId, initCriteria, ref)
          NotUsed
        }

    val streamIn: Source[StreamIn, NotUsed] = {
      import scala.concurrent.duration._
      import pekko.actor.typed.scaladsl.AskPattern._
      implicit val askTimeout: Timeout = 10.seconds
      implicit val ec: ExecutionContext = typedSystem.executionContext
      // A Source can be reused after the consumer filter has changed.
      Source
        .lazyFutureSource { () =>
          consumerFilter.ref.ask[ConsumerFilter.CurrentFilter](ConsumerFilter.GetFilter(streamId, _)).map { filter =>
            val protoCriteria = toProtoFilterCriteria(filter.criteria)
            val initReq = InitReq(streamId, minSlice, maxSlice, protoOffset, protoCriteria)

            Source
              .single(StreamIn(StreamIn.Message.Init(initReq)))
              .concat(inReqSource(filter.criteria))
          }
        }
        .mapMaterializedValue(_ => NotUsed)
    }

    val streamOut: Source[StreamOut, NotUsed] =
      addRequestHeaders(client.eventsBySlices())
        .invoke(streamIn)
        .recover {
          case ex: GrpcServiceException if ConnectionException.isTransportFailure(ex.status) =>
            // this means we couldn't connect or lost the connection, will be retried, relatively common,
            // so make it less noisy. A status returned by the producer is not a connection failure and
            // is reported with its full status and cause below.
            throw new ConnectionException(
              clientSettings.serviceName,
              clientSettings.servicePortName.getOrElse(clientSettings.defaultPort.toString),
              streamId,
              ex.status)

          case th: Throwable =>
            throw new RuntimeException(s"Failure to consume gRPC event stream for [${streamId}]", th)
        }

    streamOut.map {
      case StreamOut(StreamOut.Message.Event(event), _) =>
        if (log.isTraceEnabled)
          log.traceN(
            "Received event from [{}] persistenceId [{}] with seqNr [{}], offset [{}], source [{}]",
            clientSettings.serviceName,
            event.persistenceId,
            event.seqNr,
            GrpcReadJournal.timestampOffset(event.offset.get).timestamp,
            event.source)

        eventToEnvelope(event, streamId)

      case StreamOut(StreamOut.Message.FilteredEvent(filteredEvent), _) =>
        if (log.isTraceEnabled)
          log.traceN(
            "Received filtered event from [{}] persistenceId [{}] with seqNr [{}], offset [{}], source [{}]",
            clientSettings.serviceName,
            filteredEvent.persistenceId,
            filteredEvent.seqNr,
            GrpcReadJournal.timestampOffset(filteredEvent.offset.get).timestamp,
            filteredEvent.source)

        filteredEventToEnvelope(filteredEvent, streamId)

      case other =>
        throw new IllegalArgumentException(s"Unexpected StreamOut [${other.message.getClass.getName}]")
    }
  }

  private def toProtoFilterCriteria(criteria: Seq[ConsumerFilter.FilterCriteria]): Seq[FilterCriteria] = {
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

  private def eventToEnvelope[Evt](
      event: Event,
      // note that this is actually the producer side defined stream_id
      // not the normal entity type which is internal to the producing side
      streamId: String): EventEnvelope[Evt] = {
    require(streamId == settings.streamId, s"Stream id mismatch, was [$streamId], expected [${settings.streamId}]")
    val eventOffset = GrpcReadJournal.timestampOffset(event.offset.get, event.persistenceId, event.seqNr)
    val evt =
      event.payload.map(protoAnySerialization.deserialize(_).asInstanceOf[Evt])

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

  private def filteredEventToEnvelope[Evt](filteredEvent: FilteredEvent, entityType: String): EventEnvelope[Evt] = {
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

  // EventTimestampQuery
  override def timestampOf(persistenceId: String, sequenceNr: Long): Future[Option[Instant]] = {
    import system.dispatcher
    addRequestHeaders(client.eventTimestamp())
      .invoke(EventTimestampRequest(settings.streamId, persistenceId, sequenceNr))
      .map(_.timestamp.map(_.asJavaInstant))
  }

  // LoadEventQuery
  override def loadEnvelope[Evt](persistenceId: String, sequenceNr: Long): Future[EventEnvelope[Evt]] = {
    log.traceN(
      "Loading event from [{}] persistenceId [{}] with seqNr [{}]",
      clientSettings.serviceName,
      persistenceId,
      sequenceNr)
    import system.dispatcher
    addRequestHeaders(client.loadEvent())
      .invoke(LoadEventRequest(settings.streamId, persistenceId, sequenceNr))
      .map {
        case LoadEventResponse(LoadEventResponse.Message.Event(event), _) =>
          eventToEnvelope(event, settings.streamId)

        case LoadEventResponse(LoadEventResponse.Message.FilteredEvent(filteredEvent), _) =>
          filteredEventToEnvelope(filteredEvent, settings.streamId)

        case other =>
          throw new IllegalArgumentException(s"Unexpected LoadEventResponse [${other.message.getClass.getName}]")

      }
  }

  /**
   * Close the gRPC client. It will be automatically closed when the `ActorSystem` is terminated,
   * so invoking this is only needed when there is a need to close the resource before that.
   * After closing the `GrpcReadJournal` instance cannot be used again.
   */
  def close(): Future[Done] =
    client.close()

}
