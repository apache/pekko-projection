/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2022 - 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.r2dbc.internal

import java.time.Clock
import java.time.Instant
import java.time.{ Duration => JDuration }
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.collection.immutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import io.r2dbc.spi.Connection
import io.r2dbc.spi.Statement

import org.apache.pekko
import pekko.Done
import pekko.actor.Cancellable
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.annotation.InternalApi
import pekko.persistence.Persistence
import pekko.persistence.query.DeletedDurableState
import pekko.persistence.query.DurableStateChange
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.UpdatedDurableState
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.EventTimestampQuery
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.internal.R2dbcExecutor
import pekko.persistence.r2dbc.internal.Sql.DialectInterpolation
import pekko.persistence.typed.PersistenceId
import pekko.projection.BySlicesSourceProvider
import pekko.projection.MergeableOffset
import pekko.projection.ProjectionId
import pekko.projection.internal.ManagementState
import pekko.projection.internal.OffsetSerialization
import pekko.projection.internal.OffsetSerialization.MultipleOffsets
import pekko.projection.internal.OffsetSerialization.SingleOffset
import pekko.projection.r2dbc.R2dbcProjectionSettings
import pekko.projection.r2dbc.internal.h2.H2R2dbcOffsetStore
import pekko.projection.r2dbc.internal.mariadb.MariaDBR2dbcOffsetStore
import pekko.projection.r2dbc.internal.mysql.MySQLR2dbcOffsetStore

import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi
private[projection] object R2dbcOffsetStore {
  type SeqNr = Long
  type Pid = String

  final case class Record(slice: Int, pid: Pid, seqNr: SeqNr, timestamp: Instant)
  final case class RecordWithOffset(
      record: Record,
      offset: TimestampOffset,
      strictSeqNr: Boolean,
      fromBacktracking: Boolean,
      fromPubSub: Boolean)
  final case class RecordWithProjectionKey(record: Record, projectionKey: String)

  object State {
    val empty: State = State(Map.empty, Vector.empty, Instant.EPOCH, 0)

    def apply(records: immutable.IndexedSeq[Record]): State = {
      if (records.isEmpty) empty
      else empty.add(records)
    }
  }

  final case class State(
      byPid: Map[Pid, Record],
      latest: immutable.IndexedSeq[Record],
      oldestTimestamp: Instant,
      sizeAfterEvict: Int) {

    def size: Int = byPid.size

    def latestTimestamp: Instant =
      if (latest.isEmpty) Instant.EPOCH
      else latest.head.timestamp

    def latestOffset: Option[TimestampOffset] = {
      if (latest.isEmpty)
        None
      else
        Some(TimestampOffset(latestTimestamp, latest.map(r => r.pid -> r.seqNr).toMap))
    }

    def add(records: immutable.IndexedSeq[Record]): State = {
      records.foldLeft(this) {
        case (acc, r) =>
          val newByPid =
            acc.byPid.get(r.pid) match {
              case Some(existingRecord) =>
                if (r.seqNr > existingRecord.seqNr)
                  acc.byPid.updated(r.pid, r)
                else
                  acc.byPid // older or same seqNr
              case None =>
                acc.byPid.updated(r.pid, r)
            }

          val latestTimestamp = acc.latestTimestamp
          val newLatest =
            if (r.timestamp.isAfter(latestTimestamp)) {
              Vector(r)
            } else if (r.timestamp == latestTimestamp) {
              acc.latest.find(_.pid == r.pid) match {
                case None                 => acc.latest :+ r
                case Some(existingRecord) =>
                  // keep highest seqNr
                  if (r.seqNr >= existingRecord.seqNr)
                    acc.latest.filterNot(_.pid == r.pid) :+ r
                  else
                    acc.latest
              }
            } else {
              acc.latest // older than existing latest, keep existing latest
            }
          val newOldestTimestamp =
            if (acc.oldestTimestamp == Instant.EPOCH)
              r.timestamp // first record
            else if (r.timestamp.isBefore(acc.oldestTimestamp))
              r.timestamp
            else
              acc.oldestTimestamp // this is the normal case

          acc.copy(byPid = newByPid, latest = newLatest, oldestTimestamp = newOldestTimestamp)
      }
    }

    def isDuplicate(record: Record): Boolean = {
      byPid.get(record.pid) match {
        case Some(existingRecord) => record.seqNr <= existingRecord.seqNr
        case None                 => false
      }
    }

    def window: JDuration =
      JDuration.between(oldestTimestamp, latestTimestamp)

    private lazy val sortedByTimestamp: Vector[Record] = byPid.valuesIterator.toVector.sortBy(_.timestamp)

    lazy val latestBySlice: Vector[Record] = {
      val builder = scala.collection.mutable.Map[Int, Record]()
      sortedByTimestamp.reverseIterator.foreach { record =>
        if (!builder.contains(record.slice))
          builder.update(record.slice, record)
      }
      builder.values.toVector
    }

    def evict(until: Instant, keepNumberOfEntries: Int): State = {
      if (oldestTimestamp.isBefore(until) && size > keepNumberOfEntries) {
        val newState = State(
          sortedByTimestamp
            .take(size - keepNumberOfEntries)
            .filterNot(_.timestamp.isBefore(until)) ++
          sortedByTimestamp
            .takeRight(keepNumberOfEntries) ++ latestBySlice)
        newState.copy(sizeAfterEvict = newState.size)
      } else
        this
    }

  }

  def fromConfig(
      projectionId: ProjectionId,
      sourceProvider: Option[BySlicesSourceProvider],
      system: ActorSystem[?],
      settings: R2dbcProjectionSettings,
      r2dbcExecutor: R2dbcExecutor,
      clock: Clock = Clock.systemUTC()
  )(executionContext: ExecutionContext): R2dbcOffsetStore =
    settings.dialect match {
      case Dialect.Postgres | Dialect.Yugabyte =>
        new R2dbcOffsetStore(projectionId, sourceProvider, system, settings, r2dbcExecutor, clock)(executionContext)
      case Dialect.MySQL =>
        new MySQLR2dbcOffsetStore(projectionId, sourceProvider, system, settings, r2dbcExecutor, clock)(
          executionContext)
      case Dialect.MariaDB =>
        new MariaDBR2dbcOffsetStore(projectionId, sourceProvider, system, settings, r2dbcExecutor, clock)(
          executionContext)
      case Dialect.H2 =>
        new H2R2dbcOffsetStore(projectionId, sourceProvider, system, settings, r2dbcExecutor, clock)(executionContext)
      case other =>
        // pekko-persistence-r2dbc has more dialects than there are offset stores for
        throw new IllegalArgumentException(
          s"Dialect [$other] is not supported by pekko-projection-r2dbc. " +
          "Supported dialects are [postgres, yugabyte, mysql, mariadb, h2].")
    }

  final class RejectedEnvelope(message: String) extends IllegalStateException(message)

  sealed trait Validation

  object Validation {
    case object Accepted extends Validation
    case object Duplicate extends Validation
    case object RejectedSeqNr extends Validation
    case object RejectedBacktrackingSeqNr extends Validation

    val FutureAccepted: Future[Validation] = Future.successful(Accepted)
    val FutureDuplicate: Future[Validation] = Future.successful(Duplicate)
    val FutureRejectedSeqNr: Future[Validation] = Future.successful(RejectedSeqNr)
    val FutureRejectedBacktrackingSeqNr: Future[Validation] = Future.successful(RejectedBacktrackingSeqNr)
  }

  val FutureDone: Future[Done] = Future.successful(Done)
}

/**
 * INTERNAL API
 *
 * @param ec where the database calls run, the same as for the `r2dbcExecutor`, so that the statements
 *   of a transaction that are run after the first one don't leave the dispatcher of a blocking driver (H2)
 */
@InternalApi
private[projection] class R2dbcOffsetStore(
    projectionId: ProjectionId,
    sourceProvider: Option[BySlicesSourceProvider],
    system: ActorSystem[?],
    settings: R2dbcProjectionSettings,
    r2dbcExecutor: R2dbcExecutor,
    clock: Clock = Clock.systemUTC())(ec: ExecutionContext) {

  import R2dbcOffsetStore._

  implicit protected val dialect: Dialect = settings.dialect
  protected lazy val timestampSql: String = "transaction_timestamp()"

  // FIXME include projectionId in all log messages
  protected val logger = LoggerFactory.getLogger(this.getClass)

  private val persistenceExt = Persistence(system)

  private val evictWindow = settings.timeWindow.plus(settings.evictInterval)

  private val offsetSerialization = new OffsetSerialization(system)
  import offsetSerialization.fromStorageRepresentation
  import offsetSerialization.toStorageRepresentation

  protected val timestampOffsetTable: String = settings.timestampOffsetTableWithSchema
  protected val offsetTable: String = settings.offsetTableWithSchema
  protected val managementTable: String = settings.managementTableWithSchema

  private[projection] implicit val executionContext: ExecutionContext = ec

  private val selectTimestampOffsetSql: String = sql"""
    SELECT projection_key, slice, persistence_id, seq_nr, timestamp_offset
    FROM $timestampOffsetTable WHERE slice BETWEEN ? AND ? AND projection_name = ?"""

  protected val insertTimestampOffsetSql: String = sql"""
    INSERT INTO $timestampOffsetTable
    (projection_name, projection_key, slice, persistence_id, seq_nr, timestamp_offset, timestamp_consumed)
    VALUES (?,?,?,?,?,?, $timestampSql)"""

  private val insertTimestampOffsetBatchSql: String = {
    val values = (1 to settings.offsetBatchSize).map(_ => s"(?,?,?,?,?,?, $timestampSql)").mkString(", ")
    sql"""
    INSERT INTO $timestampOffsetTable
    (projection_name, projection_key, slice, persistence_id, seq_nr, timestamp_offset, timestamp_consumed)
    VALUES $values"""
  }

  // delete less than a timestamp
  private val deleteOldTimestampOffsetSql: String = sql"""
    DELETE FROM $timestampOffsetTable WHERE slice BETWEEN ? AND ? AND projection_name = ? AND timestamp_offset < ?
    AND NOT (persistence_id || '-' || seq_nr) = ANY (?)"""

  // delete greater than or equal a timestamp
  private val deleteNewTimestampOffsetSql: String =
    sql"DELETE FROM $timestampOffsetTable WHERE slice BETWEEN ? AND ? AND projection_name = ? AND timestamp_offset >= ?"

  private val clearTimestampOffsetSql: String =
    sql"DELETE FROM $timestampOffsetTable WHERE slice BETWEEN ? AND ? AND projection_name = ?"

  private val selectOffsetSql: String =
    sql"SELECT projection_key, current_offset, manifest, mergeable FROM $offsetTable WHERE projection_name = ?"

  protected val upsertOffsetSql: String = sql"""
    INSERT INTO $offsetTable
    (projection_name, projection_key, current_offset, manifest, mergeable, last_updated)
    VALUES (?,?,?,?,?,?)
    ON CONFLICT (projection_name, projection_key)
    DO UPDATE SET
    current_offset = excluded.current_offset,
    manifest = excluded.manifest,
    mergeable = excluded.mergeable,
    last_updated = excluded.last_updated"""

  private val clearOffsetSql: String =
    sql"DELETE FROM $offsetTable WHERE projection_name = ? AND projection_key = ?"

  private val readManagementStateSql = sql"""
    SELECT paused FROM $managementTable WHERE
    projection_name = ? AND
    projection_key = ? """

  val updateManagementStateSql: String = sql"""
    INSERT INTO $managementTable
    (projection_name, projection_key, paused, last_updated)
    VALUES (?,?,?,?)
    ON CONFLICT (projection_name, projection_key)
    DO UPDATE SET
    paused = excluded.paused,
    last_updated = excluded.last_updated"""

  // The OffsetStore instance is used by a single projectionId and there shouldn't be any concurrent
  // calls to methods that access the `state`. To detect any violations of that concurrency assumption
  // we use AtomicReference and fail if the CAS fails.
  private val state = new AtomicReference(State.empty)

  // Transient state of inflight pid -> seqNr (before they have been stored and included in `state`), which is
  // needed for at-least-once or other projections where the offset is saved afterwards. Not needed for exactly-once.
  // This can be updated concurrently with CAS retries.
  private val inflight = new AtomicReference(Map.empty[Pid, SeqNr])

  // To avoid delete requests when no new offsets have been stored since previous delete
  private val idle = new AtomicBoolean(false)

  /**
   * Schedule the periodic deletion of old timestamp offsets. Called by each run of the projection, which must cancel
   * the returned `Cancellable` when it stops. It is not scheduled when the offset store is created, because the
   * scheduled task would keep this offset store (and everything it references) alive for the lifetime of the
   * ActorSystem, also for projections that have been stopped or were never started.
   */
  def scheduleDeleteTask(): Cancellable =
    system.scheduler.scheduleWithFixedDelay(
      settings.deleteInterval,
      settings.deleteInterval,
      () => deleteOldTimestampOffsets(),
      executionContext)

  private def timestampOffsetBySlicesSourceProvider: BySlicesSourceProvider =
    sourceProvider match {
      case Some(provider) => provider
      case None           =>
        throw new IllegalArgumentException(
          s"Expected BySlicesSourceProvider to be defined when TimestampOffset is used.")
    }

  private def timestampOf(persistenceId: String, sequenceNr: Long): Future[Option[Instant]] = {
    timestampOffsetBySlicesSourceProvider match {
      case timestampQuery: EventTimestampQuery =>
        timestampQuery.timestampOf(persistenceId, sequenceNr)
      case timestampQuery: pekko.persistence.query.typed.javadsl.EventTimestampQuery =>
        import scala.jdk.FutureConverters._
        import scala.jdk.OptionConverters._
        timestampQuery.timestampOf(persistenceId, sequenceNr).asScala.map(_.toScala)
      case _ =>
        throw new IllegalArgumentException(
          s"Expected BySlicesSourceProvider to implement EventTimestampQuery when TimestampOffset is used.")
    }
  }

  def getState(): State =
    state.get()

  def getInflight(): Map[Pid, SeqNr] =
    inflight.get()

  def getOffset[Offset](): Future[Option[Offset]] = {
    getState().latestOffset match {
      case Some(t) => Future.successful(Some(t.asInstanceOf[Offset]))
      case None    => readOffset()
    }
  }

  def readOffset[Offset](): Future[Option[Offset]] = {
    // look for TimestampOffset first since that is used by akka-persistence-r2dbc,
    // and then fall back to the other more primitive offset types
    sourceProvider match {
      case Some(_) =>
        readTimestampOffset().flatMap {
          case Some(t) => Future.successful(Some(t.asInstanceOf[Offset]))
          case None    => readPrimitiveOffset()
        }
      case None =>
        readPrimitiveOffset()
    }
  }

  private def readTimestampOffset(): Future[Option[TimestampOffset]] = {
    idle.set(false)
    val oldState = state.get()

    val (minSlice, maxSlice) = {
      sourceProvider match {
        case Some(provider) => (provider.minSlice, provider.maxSlice)
        case None           => (0, persistenceExt.numberOfSlices - 1)
      }
    }

    val recordsFut = r2dbcExecutor.select("read timestamp offset")(
      conn => {
        logger.trace("reading timestamp offset for [{}]", projectionId)
        conn
          .createStatement(selectTimestampOffsetSql)
          .bind(0, minSlice)
          .bind(1, maxSlice)
          .bind(2, projectionId.name)
      },
      row => {
        val projectionKey = row.get("projection_key", classOf[String])
        val slice = row.get("slice", classOf[java.lang.Integer])
        val pid = row.get("persistence_id", classOf[String])
        val seqNr = row.get("seq_nr", classOf[java.lang.Long])
        val timestamp = row.get("timestamp_offset", classOf[Instant])
        RecordWithProjectionKey(Record(slice, pid, seqNr, timestamp), projectionKey)
      })
    recordsFut.map { recordsWithKey =>
      val newState = State(recordsWithKey.map(_.record))
      logger.debugN(
        "readTimestampOffset state with [{}] persistenceIds, oldest [{}], latest [{}]",
        newState.byPid.size,
        newState.oldestTimestamp,
        newState.latestTimestamp)
      if (!state.compareAndSet(oldState, newState))
        throw new IllegalStateException("Unexpected concurrent modification of state from readOffset.")
      clearInflight()
      if (newState == State.empty) {
        None
      } else if (moreThanOneProjectionKey(recordsWithKey)) {
        // When changing the number of projection instances (slice distribution) there
        // is a possibility that one of the previous projection instances was further behind than the backtracking
        // window, which would cause missed events if we started from latest. In that case we use the latest
        // offset of the earliest slice
        val latestBySlice = newState.latestBySlice
        val earliest = latestBySlice.minBy(_.timestamp)
        // there could be other with same timestamp, but not important to reconstruct exactly the right `seen`
        Some(TimestampOffset(earliest.timestamp, Map(earliest.pid -> earliest.seqNr)))
      } else {
        newState.latestOffset
      }
    }
  }

  private def moreThanOneProjectionKey(recordsWithKey: immutable.IndexedSeq[RecordWithProjectionKey]): Boolean = {
    if (recordsWithKey.isEmpty)
      false
    else {
      val key = recordsWithKey.head.projectionKey
      recordsWithKey.exists(_.projectionKey != key)
    }
  }

  private def readPrimitiveOffset[Offset](): Future[Option[Offset]] = {
    if (settings.isOffsetTableDefined) {
      val singleOffsets = r2dbcExecutor.select("read offset")(
        conn => {
          logger.trace("reading offset for [{}]", projectionId)
          conn
            .createStatement(selectOffsetSql)
            .bind(0, projectionId.name)
        },
        row => {
          val offsetStr = row.get("current_offset", classOf[String])
          val manifest = row.get("manifest", classOf[String])
          val mergeable = row.get("mergeable", classOf[java.lang.Boolean])
          val key = row.get("projection_key", classOf[String])

          val adaptedProjectionId = ProjectionId(projectionId.name, key)
          SingleOffset(adaptedProjectionId, manifest, offsetStr, mergeable)
        })

      singleOffsets.map { offsets =>
        val result =
          if (offsets.isEmpty) None
          else if (offsets.forall(_.mergeable)) {
            Some(
              fromStorageRepresentation[MergeableOffset[?], Offset](MultipleOffsets(offsets.toList))
                .asInstanceOf[Offset])
          } else {
            offsets.find(_.id == projectionId).map(fromStorageRepresentation[Offset, Offset])
          }

        logger.trace2("found offset [{}] for [{}]", result, projectionId)

        result
      }
    } else {
      Future.successful(None)
    }
  }

  /**
   * Like saveOffsetInTx, but in own transaction. Used by atLeastOnce.
   */
  def saveOffset(offset: OffsetPidSeqNr): Future[Done] = {
    r2dbcExecutor
      .withConnection("save offset") { conn =>
        saveOffsetInTx(conn, offset)
      }
      .map(_ => Done)(ExecutionContext.parasitic)
  }

  /**
   * This method is used together with the users' handler code and run in same transaction.
   */
  def saveOffsetInTx(conn: Connection, offset: OffsetPidSeqNr): Future[Done] = {
    offset match {
      case OffsetPidSeqNr(t: TimestampOffset, Some((pid, seqNr))) =>
        val slice = persistenceExt.sliceForPersistenceId(pid)
        val record = Record(slice, pid, seqNr, t.timestamp)
        saveTimestampOffsetInTx(conn, Vector(record))
      case OffsetPidSeqNr(_: TimestampOffset, None) =>
        throw new IllegalArgumentException("Required EventEnvelope or DurableStateChange for TimestampOffset.")
      case _ =>
        savePrimitiveOffsetInTx(conn, offset.offset)
    }
  }

  def saveOffsets(offsets: immutable.IndexedSeq[OffsetPidSeqNr]): Future[Done] = {
    r2dbcExecutor
      .withConnection("save offsets") { conn =>
        saveOffsetsInTx(conn, offsets)
      }
      .map(_ => Done)(ExecutionContext.parasitic)
  }

  def saveOffsetsInTx(conn: Connection, offsets: immutable.IndexedSeq[OffsetPidSeqNr]): Future[Done] = {
    if (offsets.isEmpty)
      FutureDone
    else if (offsets.head.offset.isInstanceOf[TimestampOffset]) {
      val records = offsets.map {
        case OffsetPidSeqNr(t: TimestampOffset, Some((pid, seqNr))) =>
          val slice = persistenceExt.sliceForPersistenceId(pid)
          Record(slice, pid, seqNr, t.timestamp)
        case OffsetPidSeqNr(_: TimestampOffset, None) =>
          throw new IllegalArgumentException("Required EventEnvelope or DurableStateChange for TimestampOffset.")
        case _ =>
          throw new IllegalArgumentException(
            "Mix of TimestampOffset and other offset type in same transaction isnot supported")
      }
      saveTimestampOffsetInTx(conn, records)
    } else {
      savePrimitiveOffsetInTx(conn, offsets.last.offset)
    }
  }

  private def saveTimestampOffsetInTx(conn: Connection, records: immutable.IndexedSeq[Record]): Future[Done] = {
    idle.set(false)
    val oldState = state.get()
    val filteredRecords = {
      if (records.size <= 1)
        records.filterNot(oldState.isDuplicate)
      else {
        // use last record for each pid
        records
          .groupBy(_.pid)
          .valuesIterator
          .collect {
            case recordsByPid if !oldState.isDuplicate(recordsByPid.last) => recordsByPid.last
          }
          .toVector
      }
    }
    if (filteredRecords.isEmpty) {
      FutureDone
    } else {
      val newState = oldState.add(filteredRecords)

      // accumulate some more than the timeWindow before evicting, and at least 10% increase of size
      // for testing keepNumberOfEntries = 0 is used
      val evictThresholdReached =
        if (settings.keepNumberOfEntries == 0) true else newState.size > (newState.sizeAfterEvict * 1.1).toInt
      val evictedNewState =
        if (newState.size > settings.keepNumberOfEntries && evictThresholdReached &&
          newState.window
            .compareTo(evictWindow) > 0) {
          val evictUntil = newState.latestTimestamp.minus(settings.timeWindow)
          val s = newState.evict(evictUntil, settings.keepNumberOfEntries)
          logger.debugN(
            "Evicted [{}] records until [{}], keeping [{}] records. Latest [{}].",
            newState.size - s.size,
            evictUntil,
            s.size,
            newState.latestTimestamp)
          s
        } else
          newState

      val offsetInserts = insertTimestampOffsetInTx(conn, filteredRecords)

      offsetInserts.map { _ =>
        if (state.compareAndSet(oldState, evictedNewState))
          cleanupInflight(evictedNewState)
        else
          throw new IllegalStateException("Unexpected concurrent modification of state from saveOffset.")
        Done
      }
    }
  }

  protected def bindTimestampOffsetRecord(stmt: Statement, record: Record, bindStartIndex: Int = 0): Statement = {
    val slice = persistenceExt.sliceForPersistenceId(record.pid)
    val minSlice = timestampOffsetBySlicesSourceProvider.minSlice
    val maxSlice = timestampOffsetBySlicesSourceProvider.maxSlice
    if (slice < minSlice || slice > maxSlice)
      throw new IllegalArgumentException(
        s"This offset store [$projectionId] manages slices " +
        s"[$minSlice - $maxSlice] but received slice [$slice] for persistenceId [${record.pid}]")

    stmt
      .bind(bindStartIndex, projectionId.name)
      .bind(bindStartIndex + 1, projectionId.key)
      .bind(bindStartIndex + 2, slice)
      .bind(bindStartIndex + 3, record.pid)
      .bind(bindStartIndex + 4, record.seqNr)
      .bind(bindStartIndex + 5, record.timestamp)
  }

  protected def insertTimestampOffsetInTx(conn: Connection, records: immutable.IndexedSeq[Record]): Future[Long] = {
    require(records.nonEmpty)

    logger.trace2("saving timestamp offset [{}], {}", records.last.timestamp, records)

    if (records.size == 1) {
      val statement = conn.createStatement(insertTimestampOffsetSql)
      val boundStatement = bindTimestampOffsetRecord(statement, records.head)
      R2dbcExecutor.updateOneInTx(boundStatement)
    } else {
      val batchSize = settings.offsetBatchSize
      val batches = if (batchSize > 0) records.size / batchSize else 0
      val batchResult = if (batches > 0) {
        val batchStatements = (0 until batches).map { i =>
          val stmt = conn.createStatement(insertTimestampOffsetBatchSql)
          records.slice(i * batchSize, i * batchSize + batchSize).zipWithIndex.foreach {
            case (rec, recIdx) =>
              bindTimestampOffsetRecord(stmt, rec, recIdx * 6) // 6 bind parameters per record
          }
          stmt
        }
        R2dbcExecutor.updateInTx(batchStatements).map(_.sum)
      } else Future.successful(0L)

      batchResult.flatMap { batchResultCount =>
        val remainingRecords = records.drop(batches * batchSize)
        if (remainingRecords.nonEmpty) {
          val statement = conn.createStatement(insertTimestampOffsetSql)
          // Bind the first record before calling add() for the rest: the R2DBC SPI requires that all parameters are bound
          // when add() is called. The PostgreSQL driver doesn't enforce that, but r2dbc-proxy fails without it.
          val boundStatement =
            remainingRecords.tail.foldLeft(bindTimestampOffsetRecord(statement, remainingRecords.head)) { (stmt, rec) =>
              stmt.add()
              bindTimestampOffsetRecord(stmt, rec)
            }
          // This "batch" statement is not efficient, see issue #897
          R2dbcExecutor
            .updateBatchInTx(boundStatement)
            .map(_ + batchResultCount)(ExecutionContext.parasitic)
        } else Future.successful(batchResultCount)
      }
    }
  }

  @tailrec private def cleanupInflight(newState: State): Unit = {
    val currentInflight = getInflight()
    val newInflight =
      currentInflight.filter {
        case (inflightPid, inflightSeqNr) =>
          newState.byPid.get(inflightPid) match {
            case Some(r) => r.seqNr < inflightSeqNr
            case None    => true
          }
      }
    if (newInflight.size >= 10000) {
      throw new IllegalStateException(
        s"Too many envelopes in-flight [${newInflight.size}]. " +
        "Please report this issue at https://github.com/apache/pekko-persistence-r2dbc")
    }
    if (!inflight.compareAndSet(currentInflight, newInflight))
      cleanupInflight(newState) // CAS retry, concurrent update of inflight
  }

  @tailrec private def clearInflight(): Unit = {
    val currentInflight = getInflight()
    if (!inflight.compareAndSet(currentInflight, Map.empty[Pid, SeqNr]))
      clearInflight() // CAS retry, concurrent update of inflight
  }

  private def savePrimitiveOffsetInTx[Offset](conn: Connection, offset: Offset): Future[Done] = {
    logger.trace("saving offset [{}]", offset)

    if (!settings.isOffsetTableDefined)
      Future.failed(
        new IllegalArgumentException(
          "Offset table has been disabled config 'pekko.projection.r2dbc.offset-store.offset-table', " +
          s"but trying to save a non-timestamp offset [$offset]"))

    val now = Instant.now(clock).toEpochMilli

    // FIXME can we move serialization outside the transaction?
    val storageReps = toStorageRepresentation(projectionId, offset)

    def upsertStmt(singleOffset: SingleOffset): Statement = {
      conn
        .createStatement(upsertOffsetSql)
        .bind(0, singleOffset.id.name)
        .bind(1, singleOffset.id.key)
        .bind(2, singleOffset.offsetStr)
        .bind(3, singleOffset.manifest)
        .bind(4, java.lang.Boolean.valueOf(singleOffset.mergeable))
        .bind(5, now)
    }

    val statements = storageReps match {
      case single: SingleOffset  => Vector(upsertStmt(single))
      case MultipleOffsets(many) => many.map(upsertStmt).toVector
    }

    R2dbcExecutor.updateInTx(statements).map(_ => Done)(ExecutionContext.parasitic)
  }

  /**
   * The stored sequence number for a persistenceId, or 0 if unknown persistenceId.
   */
  def storedSeqNr(pid: Pid): SeqNr =
    getState().byPid.get(pid) match {
      case Some(record) => record.seqNr
      case None         => 0L
    }

  def validateAll[Envelope](envelopes: Seq[Envelope]): Future[Seq[(Envelope, Validation)]] = {
    import Validation._
    envelopes
      .foldLeft(Future.successful((getInflight(), Vector.empty[(Envelope, Validation)]))) { (acc, envelope) =>
        acc.flatMap {
          case (inflight, filteredEnvelopes) =>
            createRecordWithOffset(envelope) match {
              case Some(recordWithOffset) =>
                validate(recordWithOffset, inflight).map {
                  case Accepted =>
                    (
                      inflight.updated(recordWithOffset.record.pid, recordWithOffset.record.seqNr),
                      filteredEnvelopes :+ (envelope -> Accepted))
                  case rejected =>
                    (inflight, filteredEnvelopes :+ (envelope -> rejected))
                }
              case None =>
                Future.successful((inflight, filteredEnvelopes :+ (envelope -> Accepted)))
            }
        }
      }
      .map {
        case (_, filteredEnvelopes) =>
          filteredEnvelopes
      }
  }

  /**
   * Validate if the sequence number of the envelope is the next expected, or if the envelope
   * is a duplicate that has already been processed, or there is a gap in sequence numbers that
   * should be rejected.
   */
  def validate[Envelope](envelope: Envelope): Future[Validation] = {
    createRecordWithOffset(envelope) match {
      case Some(recordWithOffset) => validate(recordWithOffset, getInflight())
      case None                   => Validation.FutureAccepted
    }
  }

  private def validate(recordWithOffset: RecordWithOffset, currentInflight: Map[Pid, SeqNr]): Future[Validation] = {
    import Validation._
    val pid = recordWithOffset.record.pid
    val seqNr = recordWithOffset.record.seqNr
    val currentState = getState()

    val duplicate = getState().isDuplicate(recordWithOffset.record)

    if (duplicate) {
      logger.trace("Filtering out duplicate sequence number [{}] for pid [{}]", seqNr, pid)
      FutureDuplicate
    } else if (recordWithOffset.strictSeqNr) {
      // Check for gaps in ordinary event sequences.
      val prevSeqNr = currentInflight.getOrElse(pid, currentState.byPid.get(pid).map(_.seqNr).getOrElse(0L))

      def logUnexpected(): Unit = {
        if (recordWithOffset.fromPubSub)
          logger.debugN(
            "Rejecting pub-sub envelope, unexpected sequence number [{}] for pid [{}], previous sequence number [{}]. Offset: {}",
            seqNr,
            pid,
            prevSeqNr,
            recordWithOffset.offset)
        else if (!recordWithOffset.fromBacktracking)
          logger.debugN(
            "Rejecting unexpected sequence number [{}] for pid [{}], previous sequence number [{}]. Offset: {}",
            seqNr,
            pid,
            prevSeqNr,
            recordWithOffset.offset)
        else
          logger.warnN(
            "Rejecting unexpected sequence number [{}] for pid [{}], previous sequence number [{}]. Offset: {}",
            seqNr,
            pid,
            prevSeqNr,
            recordWithOffset.offset)
      }

      def logUnknown(): Unit = {
        if (recordWithOffset.fromPubSub) {
          logger.debugN(
            "Rejecting pub-sub envelope, unknown sequence number [{}] for pid [{}] (might be accepted later): {}",
            seqNr,
            pid,
            recordWithOffset.offset)
        } else if (!recordWithOffset.fromBacktracking) {
          // This may happen rather frequently when using `publish-events`, after reconnecting and such.
          logger.debugN(
            "Rejecting unknown sequence number [{}] for pid [{}] (might be accepted later): {}",
            seqNr,
            pid,
            recordWithOffset.offset)
        } else {
          logger.warnN(
            "Rejecting unknown sequence number [{}] for pid [{}]. Offset: {}",
            seqNr,
            pid,
            recordWithOffset.offset)
        }
      }

      if (prevSeqNr > 0) {
        // expecting seqNr to be +1 of previously known
        val ok = seqNr == prevSeqNr + 1
        if (ok) {
          FutureAccepted
        } else if (seqNr <= currentInflight.getOrElse(pid, 0L)) {
          // currentInFlight contains those that have been processed or about to be processed in Flow,
          // but offset not saved yet => ok to handle as duplicate
          FutureDuplicate
        } else if (!recordWithOffset.fromBacktracking) {
          logUnexpected()
          FutureRejectedSeqNr
        } else {
          logUnexpected()
          // This will result in projection restart (with normal configuration)
          FutureRejectedBacktrackingSeqNr
        }
      } else if (seqNr == 1) {
        // always accept first event if no other event for that pid has been seen
        FutureAccepted
      } else {
        // Haven't see seen this pid within the time window. Since events can be missed
        // when read at the tail we will only accept it if the event with previous seqNr has timestamp
        // before the time window of the offset store.
        // Backtracking will emit missed event again.
        timestampOf(pid, seqNr - 1).map {
          case Some(previousTimestamp) =>
            val before = currentState.latestTimestamp.minus(settings.timeWindow)
            if (previousTimestamp.isBefore(before)) {
              logger.debugN(
                "Accepting envelope with pid [{}], seqNr [{}], where previous event timestamp [{}] " +
                "is before time window [{}].",
                pid,
                seqNr,
                previousTimestamp,
                before)
              Accepted
            } else if (!recordWithOffset.fromBacktracking) {
              logUnknown()
              RejectedSeqNr
            } else {
              logUnknown()
              // This will result in projection restart (with normal configuration)
              RejectedBacktrackingSeqNr
            }
          case None =>
            // previous not found, could have been deleted
            Accepted
        }
      }
    } else {
      // A snapshot represents state through its sequence number; durable-state queries may skip revisions.
      // For either, only the latest sequence number needs to advance.
      val prevSeqNr = currentInflight.getOrElse(pid, currentState.byPid.get(pid).map(_.seqNr).getOrElse(0L))
      val ok = seqNr > prevSeqNr

      if (ok) {
        FutureAccepted
      } else {
        logger.traceN("Filtering out earlier revision [{}] for pid [{}], previous revision [{}]", seqNr, pid, prevSeqNr)
        FutureDuplicate
      }
    }
  }

  @tailrec final def addInflight[Envelope](envelope: Envelope): Unit = {
    createRecordWithOffset(envelope) match {
      case Some(recordWithOffset) =>
        val currentInflight = getInflight()
        val newInflight = currentInflight.updated(recordWithOffset.record.pid, recordWithOffset.record.seqNr)
        if (!inflight.compareAndSet(currentInflight, newInflight))
          addInflight(envelope) // CAS retry, concurrent update of inflight
      case None =>
    }
  }

  @tailrec final def addInflights[Envelope](envelopes: Seq[Envelope]): Unit = {
    val currentInflight = getInflight()
    val entries = envelopes.iterator.map(createRecordWithOffset).collect {
      case Some(r) =>
        r.record.pid -> r.record.seqNr
    }
    val newInflight = currentInflight ++ entries
    if (!inflight.compareAndSet(currentInflight, newInflight))
      addInflights(envelopes) // CAS retry, concurrent update of inflight
  }

  def isInflight[Envelope](envelope: Envelope): Boolean = {
    createRecordWithOffset(envelope) match {
      case Some(recordWithOffset) =>
        val pid = recordWithOffset.record.pid
        val seqNr = recordWithOffset.record.seqNr
        getInflight().get(pid) match {
          case Some(`seqNr`) => true
          case _             => false
        }
      case None => true
    }
  }

  def deleteOldTimestampOffsets(): Future[Long] = {
    if (idle.getAndSet(true)) {
      // no new offsets stored since previous delete
      Future.successful(0)
    } else {
      val currentState = getState()
      if (currentState.size <= settings.keepNumberOfEntries || currentState.window.compareTo(settings.timeWindow) < 0) {
        // it hasn't filled up the window yet
        Future.successful(0)
      } else {
        val until = currentState.latestTimestamp.minus(settings.timeWindow)
        val minSlice = timestampOffsetBySlicesSourceProvider.minSlice
        val maxSlice = timestampOffsetBySlicesSourceProvider.maxSlice
        val notInLatestBySlice = currentState.latestBySlice.collect {
          case record if record.timestamp.isBefore(until) =>
            // note that deleteOldTimestampOffsetSql already has `AND timestamp_offset < ?`
            // and that's why timestamp >= until don't have to be included here
            s"${record.pid}-${record.seqNr}"
        }.toArray

        val result = executeDeleteOldTimestampOffsets(minSlice, maxSlice, until, notInLatestBySlice)

        result.failed.foreach { exc =>
          idle.set(false) // try again next tick
          logger.warn(
            "Failed to delete timestamp offset until [{}] for projection [{}]: {}",
            until,
            projectionId.id,
            exc.toString)
        }
        if (logger.isDebugEnabled)
          result.foreach { rows =>
            logger.debugN(
              "Deleted [{}] timestamp offset rows until [{}] for projection [{}].",
              rows,
              until,
              projectionId.id)
          }

        result
      }
    }
  }

  protected def executeDeleteOldTimestampOffsets(
      minSlice: Int,
      maxSlice: Int,
      until: Instant,
      notInLatestBySlice: Array[String]): Future[Long] = {
    r2dbcExecutor.updateOne("delete old timestamp offset") { conn =>
      conn
        .createStatement(deleteOldTimestampOffsetSql)
        .bind(0, minSlice)
        .bind(1, maxSlice)
        .bind(2, projectionId.name)
        .bind(3, until)
        .bind(4, notInLatestBySlice)
    }
  }

  /**
   * Resetting an offset. Deletes newer offsets. Used from ProjectionManagement. Doesn't update in-memory state because
   * the projection is supposed to be stopped/started for this operation.
   */
  def managementSetOffset[Offset](offset: Offset): Future[Done] = {
    offset match {
      case t: TimestampOffset =>
        r2dbcExecutor
          .withConnection("set offset") { conn =>
            deleteNewTimestampOffsetsInTx(conn, t.timestamp).flatMap { _ =>
              val records =
                if (t.seen.isEmpty) {
                  // we need some persistenceId to be able to store the new offset timestamp
                  val pid = PersistenceId("mgmt", UUID.randomUUID().toString).id
                  val slice = persistenceExt.sliceForPersistenceId(pid)
                  Vector(Record(slice, pid, seqNr = 1L, t.timestamp))
                } else
                  t.seen.iterator.map {
                    case (pid, seqNr) =>
                      val slice = persistenceExt.sliceForPersistenceId(pid)
                      Record(slice, pid, seqNr, t.timestamp)
                  }.toVector
              insertTimestampOffsetInTx(conn, records)
            }
          }
          .map(_ => Done)(ExecutionContext.parasitic)

      case _ =>
        r2dbcExecutor
          .withConnection("set offset") { conn =>
            savePrimitiveOffsetInTx(conn, offset)
          }
          .map(_ => Done)(ExecutionContext.parasitic)
    }
  }

  private def deleteNewTimestampOffsetsInTx(conn: Connection, timestamp: Instant): Future[Long] = {
    val currentState = getState()
    if (timestamp.isAfter(currentState.latestTimestamp)) {
      // nothing to delete
      Future.successful(0)
    } else {
      val minSlice = timestampOffsetBySlicesSourceProvider.minSlice
      val maxSlice = timestampOffsetBySlicesSourceProvider.maxSlice
      val result = R2dbcExecutor.updateOneInTx(
        conn
          .createStatement(deleteNewTimestampOffsetSql)
          .bind(0, minSlice)
          .bind(1, maxSlice)
          .bind(2, projectionId.name)
          .bind(3, timestamp))

      if (logger.isDebugEnabled)
        result.foreach { rows =>
          logger.debugN(
            "Deleted [{}] timestamp offset rows >= [{}] for projection [{}].",
            rows,
            timestamp,
            projectionId.id)
        }

      result
    }
  }

  /**
   * Deletes all offsets. Used from ProjectionManagement. Doesn't update in-memory state because the projection is
   * supposed to be stopped/started for this operation.
   */
  def managementClearOffset(): Future[Done] = {
    clearTimestampOffset().flatMap(_ => clearPrimitiveOffset())
  }

  private def clearTimestampOffset(): Future[Done] = {
    sourceProvider match {
      case Some(_) =>
        idle.set(false)
        r2dbcExecutor
          .updateOne("clear timestamp offset") { conn =>
            val minSlice = timestampOffsetBySlicesSourceProvider.minSlice
            val maxSlice = timestampOffsetBySlicesSourceProvider.maxSlice
            logger.debug("clearing timestamp offset for [{}]", projectionId)
            conn
              .createStatement(clearTimestampOffsetSql)
              .bind(0, minSlice)
              .bind(1, maxSlice)
              .bind(2, projectionId.name)
          }
          .map { n =>
            logger.debug("clearing timestamp offset for [{}] - executed statement returned [{}]", projectionId, n)
            Done
          }
      case None =>
        FutureDone
    }
  }

  private def clearPrimitiveOffset(): Future[Done] = {
    if (settings.isOffsetTableDefined) {
      r2dbcExecutor
        .updateOne("clear offset") { conn =>
          logger.debug("clearing offset for [{}]", projectionId)
          conn
            .createStatement(clearOffsetSql)
            .bind(0, projectionId.name)
            .bind(1, projectionId.key)
        }
        .map { n =>
          logger.debug("clearing offset for [{}] - executed statement returned [{}]", projectionId, n)
          Done
        }
    } else {
      FutureDone
    }
  }

  def readManagementState(): Future[Option[ManagementState]] = {
    def createStatement(connection: Connection) =
      connection
        .createStatement(readManagementStateSql)
        .bind(0, projectionId.name)
        .bind(1, projectionId.key)

    r2dbcExecutor
      .selectOne("read management state")(
        conn => createStatement(conn),
        row => ManagementState(row.get[java.lang.Boolean]("paused", classOf[java.lang.Boolean])))
  }

  def savePaused(paused: Boolean): Future[Done] = {
    r2dbcExecutor
      .updateOne("update management state") { conn =>
        conn
          .createStatement(updateManagementStateSql)
          .bind(0, projectionId.name)
          .bind(1, projectionId.key)
          .bind(2, paused)
          .bind(3, Instant.now(clock).toEpochMilli)
      }
      .flatMap {
        case i if i >= 1 => Future.successful(Done)
        case i           =>
          Future.failed(new RuntimeException(s"Failed to update management table for $projectionId, row count: $i"))
      }
  }

  private def createRecordWithOffset[Envelope](envelope: Envelope): Option[RecordWithOffset] = {
    envelope match {
      case eventEnvelope: EventEnvelope[?] if eventEnvelope.offset.isInstanceOf[TimestampOffset] =>
        val timestampOffset = eventEnvelope.offset.asInstanceOf[TimestampOffset]
        val slice = persistenceExt.sliceForPersistenceId(eventEnvelope.persistenceId)
        Some(
          RecordWithOffset(
            Record(slice, eventEnvelope.persistenceId, eventEnvelope.sequenceNr, timestampOffset.timestamp),
            timestampOffset,
            strictSeqNr = !EnvelopeOrigin.fromSnapshot(eventEnvelope),
            fromBacktracking = EnvelopeOrigin.fromBacktracking(eventEnvelope),
            fromPubSub = EnvelopeOrigin.fromPubSub(eventEnvelope)))
      case change: UpdatedDurableState[?] if change.offset.isInstanceOf[TimestampOffset] =>
        val timestampOffset = change.offset.asInstanceOf[TimestampOffset]
        val slice = persistenceExt.sliceForPersistenceId(change.persistenceId)
        Some(
          RecordWithOffset(
            Record(slice, change.persistenceId, change.revision, timestampOffset.timestamp),
            timestampOffset,
            strictSeqNr = false,
            fromBacktracking = false,
            fromPubSub = false))
      case change: DeletedDurableState[?] if change.offset.isInstanceOf[TimestampOffset] =>
        val timestampOffset = change.offset.asInstanceOf[TimestampOffset]
        val slice = persistenceExt.sliceForPersistenceId(change.persistenceId)
        Some(
          RecordWithOffset(
            Record(slice, change.persistenceId, change.revision, timestampOffset.timestamp),
            timestampOffset,
            strictSeqNr = false,
            fromBacktracking = false,
            fromPubSub = false))
      case change: DurableStateChange[?] if change.offset.isInstanceOf[TimestampOffset] =>
        // in case additional types are added
        throw new IllegalArgumentException(
          s"DurableStateChange [${change.getClass.getName}] not implemented yet. Please report bug at https://github.com/apache/pekko-projection/issues")
      case _ => None
    }
  }

}
