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

import java.util.ArrayDeque

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.Duration

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.annotation.InternalApi
import pekko.grpc.GrpcClientSettings
import pekko.grpc.GrpcServiceException
import pekko.grpc.scaladsl.BytesEntry
import pekko.grpc.scaladsl.Metadata
import pekko.grpc.scaladsl.StringEntry
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.ProjectionContext
import pekko.projection.grpc.internal.proto.ConsumeEventIn
import pekko.projection.grpc.internal.proto.ConsumeEventOut
import pekko.projection.grpc.internal.proto.ConsumerEventInit
import pekko.projection.grpc.internal.proto.ConsumerEventStart
import pekko.projection.grpc.internal.proto.Event
import pekko.projection.grpc.internal.proto.EventConsumerServiceClient
import pekko.projection.grpc.internal.proto.FilteredEvent
import pekko.projection.grpc.internal.proto.KeepAlive
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource
import pekko.stream.Attributes
import pekko.stream.FlowShape
import pekko.stream.Inlet
import pekko.stream.Outlet
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.FlowWithContext
import pekko.stream.scaladsl.Source
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler

import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 *
 * gRPC push protocol handler for the producing side
 */
@InternalApi
private[pekko] object EventPusher {

  private val log = LoggerFactory.getLogger(classOf[EventPusher.type])

  /** A message to the consumer, with the context of the event. There is no context for keep alive messages. */
  private[internal] type Outgoing = (ConsumeEventIn, Option[ProjectionContext])

  private val KeepAliveMessage: Outgoing =
    (ConsumeEventIn(ConsumeEventIn.Message.KeepAlive(KeepAlive.defaultInstance)), None)

  /**
   * Replicated Event Sourcing: don't push events back to the replica that they came from, or that it gets directly
   * from the replicas it is connected to. Both sides must agree on whether the stream is for a replicated entity.
   */
  private[internal] def replicatedEventOriginFilter(
      source: EventProducerSource,
      start: ConsumerEventStart): EventEnvelope[?] => Boolean =
    (start.replicaInfo, source.replicatedEventOriginFilter) match {
      case (Some(_), Some(filter)) => filter.createFilter(start.replicaInfo)
      case (None, None)            => _ => true
      case (Some(info), None)      =>
        throw new IllegalArgumentException(
          s"Stream [${source.streamId}] is not for Replicated Event Sourcing, but the consumer is the replica " +
          s"[${info.replicaId}] of a replicated entity")
      case (None, Some(_)) =>
        throw new IllegalArgumentException(
          s"Stream [${source.streamId}] is for Replicated Event Sourcing, but the consumer is not a replicated " +
          "entity that accepts edge replication")
    }

  def apply[E](
      originId: String,
      clientSettings: GrpcClientSettings,
      source: EventProducerSource,
      connectionMetadata: Metadata)(implicit system: ActorSystem[?])
      : FlowWithContext[EventEnvelope[E], ProjectionContext, Done, ProjectionContext, NotUsed] = {

    require(
      source.snapshotTransformation.isEmpty,
      s"Stream [${source.streamId}] uses starting from snapshots, which is not supported by event producer push")
    implicit val ec: ExecutionContext = system.executionContext
    val client = EventConsumerServiceClient(clientSettings)
    val protoAnySerialization = new ProtoAnySerialization(system)

    def encode(
        envelope: EventEnvelope[Any],
        consumerFilter: FilterStage.Filter,
        originFilter: EventEnvelope[?] => Boolean): Future[Option[Event]] =
      if (envelope.filtered)
        Future.successful(None)
      else if (envelope.eventOption.isEmpty)
        // the consumer would store it as a filtered event, and the event would be lost
        Future.failed(
          new IllegalArgumentException(
            s"Event of persistenceId [${envelope.persistenceId}] with seqNr [${envelope.sequenceNr}] was not loaded. " +
            "The event must be loaded by the projection before it is pushed."))
      else if (originFilter(envelope) && source.producerFilter(envelope) && consumerFilter.matches(envelope))
        ProtobufProtocolConversions.transformAndEncodeEvent(source.transformation, envelope, protoAnySerialization)
      else
        Future.successful(None)

    def filterAndTransform(
        start: ConsumerEventStart): Flow[(EventEnvelope[E], ProjectionContext), Outgoing, NotUsed] = {
      log.infoN(
        "Starting event push for stream id [{}], origin id [{}]{}",
        source.streamId,
        originId,
        start.replicaInfo.fold("")(info => s", remote replica [${info.replicaId}]"))
      val originFilter = replicatedEventOriginFilter(source, start)
      val consumerFilter = FilterStage.updateFilter(
        FilterStage.Filter.empty,
        start.filter,
        source.settings.topicTagPrefix,
        _.map(FilterStage.mapEntityIdToPid(source.entityType, _)))

      Flow[(EventEnvelope[E], ProjectionContext)]
        .mapAsync(source.settings.transformationParallelism) {
          case (envelope, context) =>
            encode(envelope.asInstanceOf[EventEnvelope[Any]], consumerFilter, originFilter).map { encoded =>
              log.traceN(
                "Pushing {}event persistenceId [{}] with seqNr [{}]",
                if (encoded.isEmpty) "filtered " else "",
                envelope.persistenceId,
                envelope.sequenceNr)
              val message = encoded match {
                case Some(event) => ConsumeEventIn.Message.Event(event)
                case None        =>
                  // push a placeholder to not get gaps in the sequence numbers on the receiving side
                  ConsumeEventIn.Message.FilteredEvent(
                    FilteredEvent(
                      persistenceId = envelope.persistenceId,
                      seqNr = envelope.sequenceNr,
                      slice = envelope.slice,
                      offset = Some(ProtobufProtocolConversions.protoOffset(envelope)),
                      source = envelope.source))
              }
              (ConsumeEventIn(message), Some(context))
            }
        }
    }

    def keepAlive: Flow[Outgoing, Outgoing, NotUsed] =
      if (source.settings.keepAliveInterval > Duration.Zero)
        Flow[Outgoing].keepAlive(source.settings.keepAliveInterval, () => KeepAliveMessage)
      else
        Flow[Outgoing]

    def connect(in: Source[ConsumeEventIn, NotUsed]): Source[ConsumeEventOut, NotUsed] = {
      val init = ConsumeEventIn(
        ConsumeEventIn.Message.Init(ConsumerEventInit(originId = originId, streamId = source.streamId)))
      connectionMetadata.asList
        .foldLeft(client.consumeEvent()) {
          case (builder, (key, StringEntry(str)))  => builder.addHeader(key, str)
          case (builder, (key, BytesEntry(bytes))) => builder.addHeader(key, bytes)
        }
        .invoke(Source.single(init).concat(in))
        .mapError {
          case ex: GrpcServiceException if ConnectionException.isTransportFailure(ex.status) =>
            new ConnectionException(
              clientSettings.serviceName,
              clientSettings.servicePortName.getOrElse(clientSettings.defaultPort.toString),
              source.streamId,
              ex.status)
        }
    }

    FlowWithContext.fromTuples(
      Flow
        .lazyFlow { () =>
          // one for each time the flow is materialized
          val start = Promise[ConsumerEventStart]()
          Flow
            .futureFlow(start.future.map(filterAndTransform))
            .via(keepAlive)
            .via(new EventPusherStage(source.streamId, connect, start))
        }
        .mapMaterializedValue(_ => NotUsed))
  }
}

/**
 * INTERNAL API
 *
 * Emits the context of an event when the consumer has acknowledged it.
 *
 * @param start completed with the first message from the consumer
 */
@InternalApi
private[pekko] class EventPusherStage(
    streamId: String,
    connect: Source[ConsumeEventIn, NotUsed] => Source[ConsumeEventOut, NotUsed],
    start: Promise[ConsumerEventStart])
    extends GraphStage[FlowShape[EventPusher.Outgoing, (Done, ProjectionContext)]] {
  import EventPusher.Outgoing

  private val in = Inlet[Outgoing]("EventPusherStage.in")
  private val out = Outlet[(Done, ProjectionContext)]("EventPusherStage.out")

  override val shape: FlowShape[Outgoing, (Done, ProjectionContext)] = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic = new GraphStageLogic(shape) {

    // Events that are sent but not acknowledged yet. The consumer acknowledges in the same order,
    // which is verified because the offset must not be stored for an event before all previous
    // events have been stored by the consumer.
    private val inFlight = new ArrayDeque[(String, Long, ProjectionContext)]()

    // hold off sending events until the consumer has started
    private var started = false

    private val toConsumer = new SubSourceOutlet[ConsumeEventIn]("EventPusherStage.toConsumer")
    private val fromConsumer = new SubSinkInlet[ConsumeEventOut]("EventPusherStage.fromConsumer")

    setHandler(in,
      new InHandler {
        override def onPush(): Unit = trySend()

        // the events in flight must still be acknowledged, the consumer completes when that is done
        override def onUpstreamFinish(): Unit =
          if (!isAvailable(in)) toConsumer.complete()
      })

    setHandler(out,
      new OutHandler {
        override def onPull(): Unit = fromConsumer.pull()
      })

    toConsumer.setHandler(new OutHandler {
      override def onPull(): Unit =
        if (!isClosed(in) && !hasBeenPulled(in)) pull(in)

      // the reason is in the response from the consumer
      override def onDownstreamFinish(cause: Throwable): Unit = ()
    })

    fromConsumer.setHandler(new InHandler {
      override def onPush(): Unit =
        fromConsumer.grab().message match {
          case ConsumeEventOut.Message.Ack(ack) =>
            val expected = inFlight.poll()
            if (expected eq null)
              throw new IllegalStateException(
                s"Unexpected ack of persistenceId [${ack.persistenceId}] with seqNr [${ack.seqNr}], no events in flight")
            val (persistenceId, seqNr, context) = expected
            if (persistenceId != ack.persistenceId || seqNr != ack.seqNr)
              throw new IllegalStateException(
                s"Unexpected ack of persistenceId [${ack.persistenceId}] with seqNr [${ack.seqNr}], " +
                s"expected persistenceId [$persistenceId] with seqNr [$seqNr]")
            push(out, (Done, context))

          case ConsumeEventOut.Message.Start(startMessage) =>
            started = true
            start.trySuccess(startMessage)
            trySend()
            fromConsumer.pull()

          case unexpected =>
            throw new IllegalArgumentException(s"Unexpected message from consumer [${unexpected.getClass.getName}]")
        }

      override def onUpstreamFinish(): Unit =
        if (isClosed(in) && inFlight.isEmpty && !isAvailable(in))
          completeStage()
        else
          // for example graceful shutdown of the consumer, the projection must be restarted to connect again
          failStage(new RuntimeException(s"Consumer completed the event push stream for stream id [$streamId]"))
    })

    private def trySend(): Unit =
      if (started && isAvailable(in)) {
        val (message, maybeContext) = grab(in)
        maybeContext.foreach { context =>
          val (persistenceId, seqNr) = message.message match {
            case ConsumeEventIn.Message.Event(event)            => (event.persistenceId, event.seqNr)
            case ConsumeEventIn.Message.FilteredEvent(filtered) => (filtered.persistenceId, filtered.seqNr)
            case unexpected                                     =>
              throw new IllegalArgumentException(s"Unexpected message [${unexpected.getClass.getName}]")
          }
          inFlight.add((persistenceId, seqNr, context))
        }
        toConsumer.push(message)
        if (isClosed(in)) toConsumer.complete()
      }

    override def preStart(): Unit =
      connect(Source.fromGraph(toConsumer.source)).runWith(fromConsumer.sink)(subFusingMaterializer)

    override def postStop(): Unit =
      start.tryFailure(new RuntimeException("Event push stream was stopped before the consumer had started"))
  }
}
