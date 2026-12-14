/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.eventsourced.scaladsl

import java.time.Instant
import java.util.Objects

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import com.typesafe.config.Config
import org.apache.pekko
import pekko.NotUsed
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.scaladsl.EventsByTagQuery
import pekko.persistence.query.scaladsl.ReadJournal
import pekko.persistence.query.typed.scaladsl.EventTimestampQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceStartingFromSnapshotsQuery
import pekko.persistence.query.typed.scaladsl.LoadEventQuery
import pekko.projection.BySlicesSourceProvider
import pekko.projection.eventsourced.EventEnvelope
import pekko.projection.internal.CanTriggerReplay
import pekko.projection.scaladsl.SourceProvider
import pekko.stream.scaladsl.Source

@ApiMayChange
object EventSourcedProvider {

  /**
   * Use a snapshot-aware journal query to turn snapshots into events for this projection.
   * The query receives the stored offset, or NoOffset for a new projection.
   *
   * @since 2.0.0
   */
  def eventsBySlicesStartingFromSnapshots[Snapshot, Event](
      system: ActorSystem[?],
      readJournalPluginId: String,
      entityType: String,
      minSlice: Int,
      maxSlice: Int)(
      transformSnapshot: Snapshot => Event)
      : SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]] = {
    val query = PersistenceQuery(system).readJournalFor[EventsBySliceStartingFromSnapshotsQuery](readJournalPluginId)
    eventsBySlicesStartingFromSnapshots[Snapshot, Event](system, query, entityType, minSlice, maxSlice)(
      transformSnapshot)
  }

  /**
   * Use a snapshot-aware journal query to turn snapshots into events for this projection.
   * The query receives the stored offset, or NoOffset for a new projection.
   * The read journal is resolved from the plugin id and the given configuration.
   *
   * @since 2.0.0
   */
  def eventsBySlicesStartingFromSnapshots[Snapshot, Event](
      system: ActorSystem[?],
      readJournalPluginId: String,
      readJournalConfig: Config,
      entityType: String,
      minSlice: Int,
      maxSlice: Int)(
      transformSnapshot: Snapshot => Event)
      : SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]] = {
    val query = PersistenceQuery(system).readJournalFor[EventsBySliceStartingFromSnapshotsQuery](readJournalPluginId,
      readJournalConfig)
    eventsBySlicesStartingFromSnapshots[Snapshot, Event](system, query, entityType, minSlice, maxSlice)(
      transformSnapshot)
  }

  /**
   * Use a snapshot-aware journal query to turn snapshots into events for this projection.
   * The query receives the stored offset, or NoOffset for a new projection.
   * Use this overload to supply an already resolved read journal.
   *
   * @since 2.0.0
   */
  def eventsBySlicesStartingFromSnapshots[Snapshot, Event](
      system: ActorSystem[?],
      query: EventsBySliceStartingFromSnapshotsQuery,
      entityType: String,
      minSlice: Int,
      maxSlice: Int)(
      transformSnapshot: Snapshot => Event)
      : SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]] = {
    class SnapshotProvider(override val minSlice: Int, override val maxSlice: Int)
        extends SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]]
        with BySlicesSourceProvider with SliceEnvelopeSupport[Event] {
      override protected def readJournal: ReadJournal = query

      override def source(offset: () => Future[Option[Offset]])
          : Future[Source[pekko.persistence.query.typed.EventEnvelope[Event], NotUsed]] =
        offset().map(start =>
          query.eventsBySlicesStartingFromSnapshots(
            entityType, minSlice, maxSlice, start.getOrElse(NoOffset), transformSnapshot))(system.executionContext)
    }

    query match {
      case replay: CanTriggerReplay =>
        new SnapshotProvider(minSlice, maxSlice) with CanTriggerReplay {
          override private[pekko] def triggerReplay(persistenceId: String, fromSeqNr: Long): Unit =
            replay.triggerReplay(persistenceId, fromSeqNr)
        }
      case _ => new SnapshotProvider(minSlice, maxSlice)
    }
  }

  def eventsByTag[Event](
      system: ActorSystem[?],
      readJournalPluginId: String,
      tag: String): SourceProvider[Offset, EventEnvelope[Event]] = {
    val eventsByTagQuery =
      PersistenceQuery(system).readJournalFor[EventsByTagQuery](readJournalPluginId)
    eventsByTag(system, eventsByTagQuery, tag)
  }

  def eventsByTag[Event](
      system: ActorSystem[?],
      readJournalPluginId: String,
      readJournalConfig: Config,
      tag: String): SourceProvider[Offset, EventEnvelope[Event]] = {
    val eventsByTagQuery =
      PersistenceQuery(system).readJournalFor[EventsByTagQuery](readJournalPluginId, readJournalConfig)
    eventsByTag(system, eventsByTagQuery, tag)
  }

  def eventsByTag[Event](
      system: ActorSystem[?],
      eventsByTagQuery: EventsByTagQuery,
      tag: String): SourceProvider[Offset, EventEnvelope[Event]] = {
    new EventsByTagSourceProvider(eventsByTagQuery, tag, system)
  }

  private class EventsByTagSourceProvider[Event](
      eventsByTagQuery: EventsByTagQuery,
      tag: String,
      system: ActorSystem[?])
      extends SourceProvider[Offset, EventEnvelope[Event]] {
    implicit val executionContext: ExecutionContext = system.executionContext

    override def source(offset: () => Future[Option[Offset]]): Future[Source[EventEnvelope[Event], NotUsed]] =
      offset().map { offsetOpt =>
        val offset = offsetOpt.getOrElse(NoOffset)
        eventsByTagQuery
          .eventsByTag(tag, offset)
          .map(env => EventEnvelope(env))
      }

    override def extractOffset(envelope: EventEnvelope[Event]): Offset = envelope.offset

    override def extractCreationTime(envelope: EventEnvelope[Event]): Long = envelope.timestamp
  }

  def eventsBySlices[Event](
      system: ActorSystem[?],
      readJournalPluginId: String,
      entityType: String,
      minSlice: Int,
      maxSlice: Int): SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]] = {
    val eventsBySlicesQuery =
      PersistenceQuery(system).readJournalFor[EventsBySliceQuery](readJournalPluginId)
    eventsBySlices(system, eventsBySlicesQuery, entityType, minSlice, maxSlice)
  }

  def eventsBySlices[Event](
      system: ActorSystem[?],
      readJournalPluginId: String,
      readJournalConfig: Config,
      entityType: String,
      minSlice: Int,
      maxSlice: Int): SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]] = {
    val eventsBySlicesQuery =
      PersistenceQuery(system).readJournalFor[EventsBySliceQuery](readJournalPluginId, readJournalConfig)
    eventsBySlices(system, eventsBySlicesQuery, entityType, minSlice, maxSlice)
  }

  def eventsBySlices[Event](
      system: ActorSystem[?],
      eventsBySlicesQuery: EventsBySliceQuery,
      entityType: String,
      minSlice: Int,
      maxSlice: Int): SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]] =
    createEventsBySlices(system, eventsBySlicesQuery, entityType, minSlice, maxSlice, None)

  /**
   * Create an events-by-slices source with a fallback query offset.
   *
   * Resolve the read journal with PersistenceQuery before calling this overload. This also supports a
   * custom read-journal configuration without changing the existing factory overloads.
   *
   * The supplier is called only when reading the stored offset succeeds but finds no offset. It can be called
   * again after a restart if no offset has been stored. A supplier failure fails source creation; it is not
   * treated as NoOffset. The supplied offset is passed to the query, not stored as a projection checkpoint.
   *
   * @since 2.0.0
   */
  def eventsBySlices[Event](
      system: ActorSystem[?],
      eventsBySlicesQuery: EventsBySliceQuery,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      initialOffset: () => Future[Offset])
      : SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]] = {
    Objects.requireNonNull(initialOffset, "initialOffset")
    createEventsBySlices(system, eventsBySlicesQuery, entityType, minSlice, maxSlice, Some(initialOffset))
  }

  private def createEventsBySlices[Event](
      system: ActorSystem[?],
      eventsBySlicesQuery: EventsBySliceQuery,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      initialOffset: Option[() => Future[Offset]])
      : SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]] = {
    eventsBySlicesQuery match {
      case query: EventsBySliceQuery with CanTriggerReplay =>
        new EventsBySlicesSourceProvider[Event](
          eventsBySlicesQuery, entityType, minSlice, maxSlice, system, initialOffset)
          with CanTriggerReplay {
          private[pekko] override def triggerReplay(persistenceId: String, fromSeqNr: Long): Unit =
            query.triggerReplay(persistenceId, fromSeqNr)
        }
      case _ if initialOffset.isEmpty =>
        new EventsBySlicesSourceProvider(eventsBySlicesQuery, entityType, minSlice, maxSlice, system)
      case _ =>
        new EventsBySlicesSourceProvider(eventsBySlicesQuery, entityType, minSlice, maxSlice, system, initialOffset)
    }
  }

  def sliceForPersistenceId(system: ActorSystem[?], readJournalPluginId: String, persistenceId: String): Int =
    PersistenceQuery(system)
      .readJournalFor[EventsBySliceQuery](readJournalPluginId)
      .sliceForPersistenceId(persistenceId)

  /** @since 2.0.0 */
  def sliceForPersistenceId(
      system: ActorSystem[?],
      readJournalPluginId: String,
      readJournalConfig: Config,
      persistenceId: String): Int =
    PersistenceQuery(system)
      .readJournalFor[EventsBySliceQuery](readJournalPluginId, readJournalConfig)
      .sliceForPersistenceId(persistenceId)

  def sliceRanges(system: ActorSystem[?], readJournalPluginId: String, numberOfRanges: Int): Seq[Range] =
    PersistenceQuery(system).readJournalFor[EventsBySliceQuery](readJournalPluginId).sliceRanges(numberOfRanges)

  /** @since 2.0.0 */
  def sliceRanges(
      system: ActorSystem[?],
      readJournalPluginId: String,
      readJournalConfig: Config,
      numberOfRanges: Int): Seq[Range] =
    PersistenceQuery(system)
      .readJournalFor[EventsBySliceQuery](readJournalPluginId, readJournalConfig)
      .sliceRanges(numberOfRanges)

  private class EventsBySlicesSourceProvider[Event](
      eventsBySlicesQuery: EventsBySliceQuery,
      entityType: String,
      override val minSlice: Int,
      override val maxSlice: Int,
      system: ActorSystem[?],
      initialOffset: Option[() => Future[Offset]])
      extends SourceProvider[Offset, pekko.persistence.query.typed.EventEnvelope[Event]]
      with BySlicesSourceProvider
      with SliceEnvelopeSupport[Event] {
    override protected def readJournal: ReadJournal = eventsBySlicesQuery

    def this(
        eventsBySlicesQuery: EventsBySliceQuery,
        entityType: String,
        minSlice: Int,
        maxSlice: Int,
        system: ActorSystem[?]) =
      this(eventsBySlicesQuery, entityType, minSlice, maxSlice, system, None)

    implicit val executionContext: ExecutionContext = system.executionContext

    override def source(offset: () => Future[Option[Offset]])
        : Future[Source[pekko.persistence.query.typed.EventEnvelope[Event], NotUsed]] = {
      def sourceAt(offset: Offset) = eventsBySlicesQuery.eventsBySlices[Event](entityType, minSlice, maxSlice, offset)

      val storedOffset = offset()
      initialOffset match {
        case None          => storedOffset.map(offset => sourceAt(offset.getOrElse(NoOffset)))
        case Some(initial) =>
          storedOffset.flatMap {
            case Some(offset) => Future.successful(sourceAt(offset))
            case None         => initial().map(value => sourceAt(Objects.requireNonNull(value, "initialOffset result")))
          }
      }
    }

  }

  // The snapshot and regular query SPIs are independent. Inspect the original journal for optional lookups.
  private trait SliceEnvelopeSupport[Event] extends EventTimestampQuery with LoadEventQuery {
    protected def readJournal: ReadJournal

    def extractOffset(envelope: pekko.persistence.query.typed.EventEnvelope[Event]): Offset = envelope.offset

    def extractCreationTime(envelope: pekko.persistence.query.typed.EventEnvelope[Event]): Long =
      envelope.timestamp

    override def timestampOf(persistenceId: String, sequenceNr: Long): Future[Option[Instant]] =
      readJournal match {
        case timestampQuery: EventTimestampQuery =>
          timestampQuery.timestampOf(persistenceId, sequenceNr)
        case _ =>
          Future.failed(
            new IllegalStateException(
              s"[${readJournal.getClass.getName}] must implement [${classOf[EventTimestampQuery].getName}]"))
      }

    override def loadEnvelope[Evt](
        persistenceId: String,
        sequenceNr: Long): Future[pekko.persistence.query.typed.EventEnvelope[Evt]] =
      readJournal match {
        case loadEventQuery: LoadEventQuery =>
          loadEventQuery.loadEnvelope(persistenceId, sequenceNr)
        case _ =>
          Future.failed(
            new IllegalStateException(
              s"[${readJournal.getClass.getName}] must implement [${classOf[LoadEventQuery].getName}]"))
      }
  }

}
