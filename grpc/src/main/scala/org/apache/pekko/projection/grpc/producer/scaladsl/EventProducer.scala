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

package org.apache.pekko.projection.grpc.producer.scaladsl

import scala.concurrent.Future
import scala.reflect.ClassTag

import org.apache.pekko
import pekko.Done
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.annotation.InternalApi
import pekko.grpc.scaladsl.Metadata
import pekko.http.scaladsl.model.HttpRequest
import pekko.http.scaladsl.model.HttpResponse
import pekko.persistence.query.Offset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.scaladsl.ReadJournal
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.CurrentEventsByPersistenceIdStartingFromSnapshotQuery
import pekko.persistence.query.typed.scaladsl.CurrentEventsByPersistenceIdTypedQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceStartingFromSnapshotsQuery
import pekko.projection.grpc.internal.EventProducerServiceImpl
import pekko.projection.grpc.internal.EventProducerServiceImpl.StreamQueries
import pekko.projection.grpc.internal.TopicFilter
import pekko.projection.grpc.internal.proto.EventProducerServicePowerApiHandler
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.producer.javadsl.{ Transformation => JTransformation }
import pekko.projection.grpc.replication.internal.EventOriginFilter

/**
 * The event producer implementation that can be included a gRPC route in a Pekko HTTP server.
 */
@ApiMayChange
object EventProducer {

  object EventProducerSource {
    def apply(
        entityType: String,
        streamId: String,
        transformation: Transformation,
        settings: EventProducerSettings): EventProducerSource =
      new EventProducerSource(
        entityType,
        streamId,
        transformation,
        settings,
        _ => true,
        snapshotTransformation = None,
        replicatedEventOriginFilter = None)

    def apply[Event](
        entityType: String,
        streamId: String,
        transformation: Transformation,
        settings: EventProducerSettings,
        producerFilter: EventEnvelope[Event] => Boolean): EventProducerSource =
      new EventProducerSource(
        entityType,
        streamId,
        transformation,
        settings,
        producerFilter.asInstanceOf[EventEnvelope[Any] => Boolean],
        snapshotTransformation = None,
        replicatedEventOriginFilter = None)

  }

  /**
   * @param entityType     The internal entity type name
   * @param streamId       The public, logical, stream id that consumers use to consume this source
   * @param transformation Transformations for turning the internal events to public message types
   * @param settings       The event producer settings used (can be shared for multiple sources)
   */
  @ApiMayChange
  final class EventProducerSource private (
      val entityType: String,
      val streamId: String,
      val transformation: Transformation,
      val settings: EventProducerSettings,
      val producerFilter: EventEnvelope[Any] => Boolean,
      private[pekko] val snapshotTransformation: Option[Any => Any],
      /** INTERNAL API */
      @InternalApi private[pekko] val replicatedEventOriginFilter: Option[EventOriginFilter]) {
    require(entityType.nonEmpty, "Entity type name must not be empty")
    require(streamId.nonEmpty, "Stream id must not be empty")
    require(producerFilter ne null, "Producer filter must not be null")

    /**
     * Replace the producer filter with a topic expression against tags with the configured topic prefix.
     * `+` matches one level, and a final `#` matches zero or more levels. A lone `#` includes all events,
     * even if they are not tagged with a topic. Like other producer filters, this does not filter replay.
     *
     * @since 2.0.0
     */
    def withTopicProducerFilter(topicExpression: String): EventProducerSource =
      withProducerFilter[Any](TopicFilter(topicExpression, settings.topicTagPrefix))

    def withProducerFilter[Event](producerFilter: EventEnvelope[Event] => Boolean): EventProducerSource =
      new EventProducerSource(
        entityType,
        streamId,
        transformation,
        settings,
        producerFilter.asInstanceOf[EventEnvelope[Any] => Boolean],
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
    def withStartingFromSnapshots[Snapshot, Event](transform: Snapshot => Event): EventProducerSource = {
      require(transform ne null, "Snapshot transformation must not be null")
      val nonNullTransform: Any => Any = { snapshot =>
        val event = transform(snapshot.asInstanceOf[Snapshot])
        if (event.asInstanceOf[AnyRef] eq null)
          throw new NullPointerException(
            "Snapshot transformation must not return null; use Transformation to omit events")
        event
      }
      new EventProducerSource(
        entityType,
        streamId,
        transformation,
        settings,
        producerFilter,
        Some(nonNullTransform),
        replicatedEventOriginFilter)
    }

    /**
     * INTERNAL API
     */
    @InternalApi private[pekko] def withReplicatedEventOriginFilter(filter: EventOriginFilter): EventProducerSource =
      new EventProducerSource(
        entityType,
        streamId,
        transformation,
        settings,
        producerFilter,
        snapshotTransformation,
        Some(filter))

  }

  @ApiMayChange
  object Transformation {

    /**
     * Starting point for registering event transformations. Use `Transformation.identity` to publish events unchanged.
     */
    val empty: Transformation = new Transformation(
      mappers = Map.empty,
      orElse = envelope =>
        Future.failed(new IllegalArgumentException(
          s"Missing transformation for event [${envelope.event.getClass}]. " +
          "Register a mapper or use Transformation.identity to publish events unchanged.")))

    /**
     * No transformation. Pass through each event as is.
     */
    val identity: Transformation =
      new Transformation(mappers = Map.empty, orElse = envelope => Future.successful(envelope.eventOption))
  }

  /**
   * Transformation of events to the external (public) representation.
   * Events can be excluded by mapping them to `None`.
   */
  @ApiMayChange
  final class Transformation private (
      private[pekko] val mappers: Map[Class[?], EventEnvelope[Any] => Future[Option[Any]]],
      private[pekko] val orElse: EventEnvelope[Any] => Future[Option[Any]]) {

    /**
     * @param f A function that is fed each event, and the possible additional metadata
     */
    def registerAsyncEnvelopeMapper[A: ClassTag, B](f: EventEnvelope[A] => Future[Option[B]]): Transformation = {
      val clazz = implicitly[ClassTag[A]].runtimeClass
      new Transformation(mappers.updated(clazz, f.asInstanceOf[EventEnvelope[Any] => Future[Option[Any]]]), orElse)
    }

    /**
     * Register a synchronous mapper that can read the event envelope, including its metadata.
     * Return `None` to omit the event. The mapper must not block.
     *
     * @since 2.0.0
     */
    def registerEnvelopeMapper[A: ClassTag, B](mapEnvelope: EventEnvelope[A] => Option[B]): Transformation =
      registerAsyncEnvelopeMapper[A, B] { envelope =>
        val mapped = mapEnvelope(envelope)
        Future.successful(mapped)
      }

    def registerAsyncMapper[A: ClassTag, B](f: A => Future[Option[B]]): Transformation = {
      val clazz = implicitly[ClassTag[A]].runtimeClass
      new Transformation(
        mappers.updated(clazz, (envelope: EventEnvelope[Any]) => f(envelope.event.asInstanceOf[A])),
        orElse)
    }

    def registerMapper[A: ClassTag, B](f: A => Option[B]): Transformation = {
      registerAsyncMapper[A, B](event => Future.successful(f(event)))
    }

    def registerAsyncOrElseMapper(f: Any => Future[Option[Any]]): Transformation = {
      new Transformation(mappers, (envelope: EventEnvelope[Any]) => f(envelope.event))
    }

    def registerOrElseMapper(f: Any => Option[Any]): Transformation = {
      registerAsyncOrElseMapper(event => Future.successful(f(event)))
    }

    def registerAsyncEnvelopeOrElseMapper(m: EventEnvelope[Any] => Future[Option[Any]]): Transformation = {
      new Transformation(mappers, m)
    }

    private[pekko] def apply(envelope: EventEnvelope[Any]): Future[Option[Any]] = {
      val mapper = mappers.getOrElse(envelope.event.getClass, orElse)
      mapper.apply(envelope)
    }

    private[pekko] def toJava: JTransformation =
      new JTransformation(this)
  }

  /**
   * The gRPC route that can be included in a Pekko HTTP server.
   */
  def grpcServiceHandler(source: EventProducerSource)(
      implicit system: ActorSystem[?]): PartialFunction[HttpRequest, scala.concurrent.Future[HttpResponse]] =
    grpcServiceHandler(Set(source))

  /**
   * The gRPC route that can be included in a Pekko HTTP server.
   *
   * @param sources All sources that should be available from this event producer
   */
  def grpcServiceHandler(sources: Set[EventProducerSource])(
      implicit system: ActorSystem[?]): PartialFunction[HttpRequest, scala.concurrent.Future[HttpResponse]] = {

    grpcServiceHandler(sources, None)
  }

  /**
   * The gRPC route that can be included in a Pekko HTTP server.
   *
   * @param sources All sources that should be available from this event producer
   * @param interceptor An optional request interceptor applied to each request to the service
   */
  def grpcServiceHandler(sources: Set[EventProducerSource], interceptor: Option[EventProducerInterceptor])(
      implicit system: ActorSystem[?]): PartialFunction[HttpRequest, scala.concurrent.Future[HttpResponse]] = {

    EventProducerServicePowerApiHandler.partial(
      new EventProducerServiceImpl(
        system,
        streamQueriesForSources(sources, system),
        sources,
        interceptor))
  }

  /** Resolve query capabilities at service construction, not for each envelope. */
  private[pekko] def streamQueriesForSources(
      sources: Set[EventProducerSource],
      system: ActorSystem[?]): Map[String, StreamQueries] = {
    val journals = queriesForStreamIds(sources, system)
    sources.iterator.map { source =>
      val journal = journals(source.streamId)
      def required[Query <: ReadJournal: ClassTag]: Query = journal match {
        case q: Query => q
        case _        =>
          val expected = implicitly[ClassTag[Query]].runtimeClass.getSimpleName
          throw new IllegalArgumentException(
            s"Query plugin [${source.settings.queryPluginId}] for stream [${source.streamId}] " +
            s"must implement [$expected], but was [${journal.getClass.getName}]")
      }

      val queries = source.snapshotTransformation match {
        case None =>
          val live = required[EventsBySliceQuery]
          val replay = required[CurrentEventsByPersistenceIdTypedQuery]
          StreamQueries(
            journal,
            (minSlice: Int, maxSlice: Int, offset: Offset) =>
              live.eventsBySlices[Any](source.entityType, minSlice, maxSlice, offset),
            (pid: String, fromSeqNr: Long) =>
              replay.currentEventsByPersistenceIdTyped[Any](pid, fromSeqNr, Long.MaxValue))
        case Some(transform) =>
          val live = required[EventsBySliceStartingFromSnapshotsQuery]
          val replay = required[CurrentEventsByPersistenceIdStartingFromSnapshotQuery]
          StreamQueries(
            journal,
            (minSlice: Int, maxSlice: Int, offset: Offset) =>
              live.eventsBySlicesStartingFromSnapshots(source.entityType, minSlice, maxSlice, offset, transform),
            (pid: String, fromSeqNr: Long) =>
              replay.currentEventsByPersistenceIdStartingFromSnapshot(pid, fromSeqNr, Long.MaxValue, transform))
      }
      source.streamId -> queries
    }.toMap
  }

  private def queriesForStreamIds(
      sources: Set[EventProducerSource],
      system: ActorSystem[?]): Map[String, ReadJournal] = {
    val streamIds = sources.map(_.streamId)
    require(
      streamIds.size == sources.size,
      s"EventProducerSource set contains duplicate stream id, each stream id must be unique, all stream ids: [${streamIds
          .mkString(", ")}]")

    val queryPluginsIds = sources.groupBy { eps =>
      require(
        eps.settings.queryPluginId.nonEmpty,
        s"Configuration property [org.apache.pekko.projection.grpc.producer.query-plugin-id] must be defined for stream id [${eps.streamId}].")
      eps.settings.queryPluginId
    }

    queryPluginsIds.flatMap {
      case (queryPluginId, sourcesUsingIt) =>
        val eventsBySlicesQuery =
          PersistenceQuery(system)
            .readJournalFor[ReadJournal](queryPluginId)

        sourcesUsingIt.map(eps => eps.streamId -> eventsBySlicesQuery)
    }
  }

}

/**
 * Interceptor allowing for example authentication/authorization of incoming requests to consume a specific stream.
 */
@ApiMayChange
trait EventProducerInterceptor {

  /**
   * Let's requests through if method returns, can fail request by throwing asynchronously failing the returned
   * future with a [[org.apache.pekko.grpc.GrpcServiceException]]
   */
  def intercept(streamId: String, requestMetadata: Metadata): Future[Done]

}
