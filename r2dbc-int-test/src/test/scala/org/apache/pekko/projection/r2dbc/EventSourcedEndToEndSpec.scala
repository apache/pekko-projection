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

package org.apache.pekko.projection.r2dbc

import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Future
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.testkit.typed.scaladsl.TestProbe
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Behavior
import pekko.actor.typed.scaladsl.Behaviors
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.persistence.query.Offset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.JournalSettings
import pekko.persistence.r2dbc.QuerySettings
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.internal.Sql.DialectInterpolation
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.scaladsl.Effect
import pekko.persistence.typed.scaladsl.EventSourcedBehavior
import pekko.projection.ProjectionBehavior
import pekko.projection.ProjectionId
import pekko.projection.TestStatusObserver
import pekko.projection.eventsourced.scaladsl.EventSourcedProvider
import pekko.projection.r2dbc.internal.R2dbcOffsetStore.RejectedEnvelope
import pekko.projection.r2dbc.scaladsl.R2dbcHandler
import pekko.projection.r2dbc.scaladsl.R2dbcProjection
import pekko.projection.r2dbc.scaladsl.R2dbcSession
import pekko.projection.scaladsl.ProjectionManagement
import pekko.serialization.SerializationExtension
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.scalatest.wordspec.AnyWordSpecLike
import org.slf4j.LoggerFactory

object EventSourcedEndToEndSpec {

  val config: Config = ConfigFactory
    .parseString("""
    pekko.persistence.r2dbc {
      query {
        refresh-interval = 500 millis
        # stress more by using a small buffer (sql limit)
        buffer-size = 10

        backtracking.behind-current-time = 5 seconds
      }
    }
    """)
    .withFallback(TestConfig.config)

  object Persister {
    sealed trait Command
    final case class Persist(payload: Any) extends Command
    final case class PersistWithAck(payload: Any, replyTo: ActorRef[Done]) extends Command
    final case class PersistAll(payloads: List[Any]) extends Command
    final case class Ping(replyTo: ActorRef[Done]) extends Command
    final case class Stop(replyTo: ActorRef[Done]) extends Command

    def apply(pid: PersistenceId): Behavior[Command] = {
      Behaviors.setup { context =>
        EventSourcedBehavior[Command, Any, String](persistenceId = pid, "",
          {
            (_, command) =>
              command match {
                case command: Persist =>
                  context.log.debugN(
                    "Persist [{}], pid [{}], seqNr [{}]",
                    command.payload,
                    pid.id,
                    EventSourcedBehavior.lastSequenceNumber(context) + 1)
                  Effect.persist(command.payload)
                case command: PersistWithAck =>
                  context.log.debugN(
                    "Persist [{}], pid [{}], seqNr [{}]",
                    command.payload,
                    pid.id,
                    EventSourcedBehavior.lastSequenceNumber(context) + 1)
                  Effect.persist(command.payload).thenRun(_ => command.replyTo ! Done)
                case command: PersistAll =>
                  if (context.log.isDebugEnabled)
                    context.log.debugN(
                      "PersistAll [{}], pid [{}], seqNr [{}]",
                      command.payloads.mkString(","),
                      pid.id,
                      EventSourcedBehavior.lastSequenceNumber(context) + 1)
                  Effect.persist(command.payloads)
                case Ping(replyTo) =>
                  replyTo ! Done
                  Effect.none
                case Stop(replyTo) =>
                  replyTo ! Done
                  Effect.stop()
              }
          }, (_, _) => "")
      }
    }
  }

  final case class Processed(projectionId: ProjectionId, envelope: EventEnvelope[String])

  class TestHandler(projectionId: ProjectionId, probe: ActorRef[Processed])
      extends R2dbcHandler[EventEnvelope[String]] {
    private val log = LoggerFactory.getLogger(getClass)

    override def process(session: R2dbcSession, envelope: EventEnvelope[String]): Future[Done] = {
      log.debug2("{} Processed {}", projectionId.key, envelope.event)
      probe ! Processed(projectionId, envelope)
      Future.successful(Done)
    }
  }

}

class EventSourcedEndToEndSpec
    extends ScalaTestWithActorTestKit(EventSourcedEndToEndSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {
  import EventSourcedEndToEndSpec._

  override def typedSystem: ActorSystem[?] = system

  private val log = LoggerFactory.getLogger(getClass)

  private val journalSettings = JournalSettings(system.settings.config.getConfig("pekko.persistence.r2dbc.journal"))
  private val querySettings = QuerySettings(system.settings.config.getConfig("pekko.persistence.r2dbc.query"))
  private val projectionSettings = R2dbcProjectionSettings(system)
  private val stringSerializer = SerializationExtension(system).serializerFor(classOf[String])
  private implicit val dialect: Dialect = projectionSettings.dialect
  private lazy val initialOffsetReadJournal =
    PersistenceQuery(system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)

  private def stopProjection(ref: ActorRef[ProjectionBehavior.Command]): Unit = {
    val termination = createTestProbe[Any]()
    ref ! ProjectionBehavior.Stop
    termination.expectTerminated(ref)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
  }

  // to be able to store events with specific timestamps
  private def writeEvent(persistenceId: String, seqNr: Long, timestamp: Instant, event: String): Unit = {
    log.debugN("Write test event [{}] [{}] [{}] at time [{}]", persistenceId, seqNr, event, timestamp)
    val insertEventSql = sql"""
      INSERT INTO ${journalSettings.journalTableWithSchema}
      (slice, entity_type, persistence_id, seq_nr, db_timestamp, writer, adapter_manifest, event_ser_id, event_ser_manifest, event_payload)
      VALUES (?, ?, ?, ?, ?, '', '', ?, '', ?)"""

    val entityType = PersistenceId.extractEntityType(persistenceId)
    val slice = persistenceExt.sliceForPersistenceId(persistenceId)

    val result = r2dbcExecutor.updateOne("test writeEvent") { connection =>
      connection
        .createStatement(insertEventSql)
        .bind(0, slice)
        .bind(1, entityType)
        .bind(2, persistenceId)
        .bind(3, seqNr)
        .bind(4, timestamp)
        .bind(5, stringSerializer.identifier)
        .bind(6, stringSerializer.toBinary(event))
    }
    result.futureValue shouldBe 1
  }

  private def startProjections(
      entityType: String,
      projectionName: String,
      nrOfProjections: Int,
      processedProbe: ActorRef[Processed]): Vector[ActorRef[ProjectionBehavior.Command]] = {
    val sliceRanges = EventSourcedProvider.sliceRanges(system, R2dbcReadJournal.Identifier, nrOfProjections)

    sliceRanges.map { range =>
      val projectionId = ProjectionId(projectionName, s"${range.min}-${range.max}")
      val sourceProvider =
        EventSourcedProvider
          .eventsBySlices[String](system, R2dbcReadJournal.Identifier, entityType, range.min, range.max)
      val projection = R2dbcProjection
        .exactlyOnce(
          projectionId,
          Some(projectionSettings),
          sourceProvider = sourceProvider,
          handler = () => new TestHandler(projectionId, processedProbe.ref))
      spawn(ProjectionBehavior(projection))
    }.toVector
  }

  private def mkEvent(n: Int): String = {
    val template = "0000000"
    val s = n.toString
    "e" + (template + s).takeRight(5)
  }

  private def assertEventsProcessed(
      expectedEvents: Vector[String],
      processedProbe: TestProbe[Processed],
      verifyProjectionId: Boolean): Unit = {
    val expectedNumberOfEvents = expectedEvents.size
    var processed = Vector.empty[Processed]

    (1 to expectedNumberOfEvents).foreach { _ =>
      // not using receiveMessages(expectedEvents) for better logging in case of failure
      try {
        processed :+= processedProbe.receiveMessage(15.seconds)
      } catch {
        case e: AssertionError =>
          val missing = expectedEvents.diff(processed.map(_.envelope.event))
          log.error(s"Processed [${processed.size}] events, but expected [$expectedNumberOfEvents]. " +
            s"Missing [${missing.mkString(",")}]. " +
            s"Received [${processed.map(p =>
                s"(${p.envelope.event}, ${p.envelope.persistenceId}, ${p.envelope.sequenceNr})").mkString(", ")}]. ")
          throw e
      }
    }

    if (verifyProjectionId) {
      val byPid = processed.groupBy(_.envelope.persistenceId)
      byPid.foreach {
        case (_, processedByPid) =>
          // all events of a pid must be processed by the same projection instance
          processedByPid.map(_.projectionId).toSet.size shouldBe 1
          // processed events in right order
          processedByPid.map(_.envelope.sequenceNr).toVector shouldBe (1 to processedByPid.size).toVector
      }
    }
  }

  "A R2DBC projection with eventsBySlices source" must {

    "handle all events exactlyOnce" in {
      val numberOfEntities = 20
      val numberOfEvents = numberOfEntities * 10
      val entityType = nextEntityType()

      val entities = (0 until numberOfEntities).map { n =>
        val persistenceId = PersistenceId(entityType, s"p$n")
        spawn(Persister(persistenceId), s"$entityType-p$n")
      }

      // write some before starting the projections
      var n = 1
      while (n <= 50) {
        val p = n % numberOfEntities
        // mix some persist 1 and persist 3 events
        if (n % 7 == 0) {
          entities(p) ! Persister.PersistAll((0 until 3).map(i => mkEvent(n + i)).toList)
          n += 3
        } else {
          entities(p) ! Persister.Persist(mkEvent(n))
          n += 1
        }
      }

      val projectionName = UUID.randomUUID().toString
      val processedProbe = createTestProbe[Processed]()
      val projections = startProjections(entityType, projectionName, nrOfProjections = 4, processedProbe.ref)

      // give them some time to start before writing more events
      Thread.sleep(500)

      while (n <= numberOfEvents) {
        val p = n % numberOfEntities
        entities(p) ! Persister.Persist(mkEvent(n))

        // stop projections
        if (n == numberOfEvents / 2) {
          val probe = createTestProbe()
          projections.foreach { ref =>
            ref ! ProjectionBehavior.Stop
            probe.expectTerminated(ref)
          }
        }

        // resume projections again
        if (n == (numberOfEvents / 2) + 20)
          startProjections(entityType, projectionName, nrOfProjections = 4, processedProbe.ref)

        if (n % 10 == 0)
          Thread.sleep(50)
        else if (n % 25 == 0)
          Thread.sleep(1500)

        n += 1
      }

      val expectedEvents = (1 to numberOfEvents).map(mkEvent).toVector
      assertEventsProcessed(expectedEvents, processedProbe, verifyProjectionId = true)

      projections.foreach(_ ! ProjectionBehavior.Stop)
    }

    "use the initial query offset only until the projection stores its first checkpoint" in {
      val entityType = nextEntityType()
      val archivedPid = nextPid(entityType)
      val firstPid = nextPid(entityType)
      val secondPid = nextPid(entityType)
      val newPid = nextPid(entityType)
      val sliceRange = EventSourcedProvider.sliceRanges(system, R2dbcReadJournal.Identifier, 1).head
      val projectionId = ProjectionId(UUID.randomUUID().toString, s"${sliceRange.min}-${sliceRange.max}")
      val processed = createTestProbe[Processed]()
      val committed = createTestProbe[(String, Long)]()
      val statuses = createTestProbe[TestStatusObserver.Status]()
      val startsWithoutOffset = new AtomicInteger

      val firstAt = TestClock.nowMicros().instant().minusSeconds(30)
      val secondAt = firstAt.plusMillis(1)
      val initialAt = firstAt.minusMillis(1)
      // This control is outside the query backtracking window; the start offset is not a replay cutoff.
      val archivedAt = initialAt.minusMillis(querySettings.backtrackingWindow.toMillis).minusSeconds(60)
      writeEvent(archivedPid, 1L, archivedAt, "archived")
      writeEvent(firstPid, 1L, firstAt, "first")
      writeEvent(secondPid, 1L, secondAt, "second")

      val initialOffset: Offset = TimestampOffset(initialAt, Map.empty)
      val supplyInitialOffset = () =>
        if (startsWithoutOffset.incrementAndGet() == 1) Future.successful(initialOffset)
        else Future.failed(new IllegalStateException("The restart should use a stored offset"))

      def startProjection(): ActorRef[ProjectionBehavior.Command] = {
        val sourceProvider = EventSourcedProvider.eventsBySlices[String](
          system,
          initialOffsetReadJournal,
          entityType,
          sliceRange.min,
          sliceRange.max,
          supplyInitialOffset)
        val projection = R2dbcProjection.exactlyOnce(
          projectionId,
          Some(projectionSettings),
          sourceProvider,
          () => new TestHandler(projectionId, processed.ref))
          .withStatusObserver(new TestStatusObserver[EventEnvelope[String]](statuses.ref) {
            override def offsetProgress(id: ProjectionId, envelope: EventEnvelope[String]): Unit =
              committed.ref ! (envelope.persistenceId -> envelope.sequenceNr)
          })
        spawn(ProjectionBehavior(projection))
      }

      def nextEvent(expectedPid: String, expectedSeqNr: Long, expectedEvent: String): Unit = {
        val envelope = processed.receiveMessage().envelope
        (envelope.persistenceId, envelope.sequenceNr, envelope.event) shouldBe
        ((expectedPid, expectedSeqNr, expectedEvent))
      }

      val firstRun = startProjection()
      try {
        nextEvent(firstPid, 1L, "first")
        nextEvent(secondPid, 1L, "second")
        // Wait for both offsets to be committed before stopping. This deliberately does not ask
        // ProjectionManagement for the offset: a management read that reaches the restarted projection
        // while it is reading its own start offset fails the stream in R2dbcOffsetStore.
        committed.expectMessage(firstPid -> 1L)
        committed.expectMessage(secondPid -> 1L)
      } finally stopProjection(firstRun)

      writeEvent(firstPid, 2L, secondAt.plusMillis(1), "resumed")
      writeEvent(newPid, 1L, secondAt.plusMillis(2), "new")
      val restarted = startProjection()
      try {
        nextEvent(firstPid, 2L, "resumed")
        nextEvent(newPid, 1L, "new")
        startsWithoutOffset.get() shouldBe 1
      } finally stopProjection(restarted)
    }

    "process the preceding event across the initial query offset via backtracking" in {
      val entityType = nextEntityType()
      val pid = nextPid(entityType)
      val archivedPid = nextPid(entityType)
      val sliceRange = initialOffsetReadJournal.sliceRanges(1).head
      val projectionId = ProjectionId(UUID.randomUUID().toString, s"${sliceRange.min}-${sliceRange.max}")
      val processed = createTestProbe[Processed]()
      val committed = createTestProbe[Done]()
      val statuses = createTestProbe[TestStatusObserver.Status]()
      val initialAt = TestClock.nowMicros().instant().minusSeconds(30)
      val firstAt = initialAt.minusMillis(1L)
      val secondAt = initialAt.plusMillis(1L)
      val outsideBacktracking = initialAt.minusMillis(querySettings.backtrackingWindow.toMillis)
        .minusMillis(querySettings.backtrackingBehindCurrentTime.toMillis).minusSeconds(60)
      writeEvent(archivedPid, 1L, outsideBacktracking, "archived")
      writeEvent(pid, 1L, firstAt, "predecessor")
      writeEvent(pid, 2L, secondAt, "successor")

      val source = EventSourcedProvider.eventsBySlices[String](
        system,
        initialOffsetReadJournal,
        entityType,
        sliceRange.min,
        sliceRange.max,
        () => Future.successful(TimestampOffset(initialAt, Map.empty)))
      val projection = R2dbcProjection.exactlyOnce(
        projectionId,
        Some(projectionSettings),
        source,
        () => new TestHandler(projectionId, processed.ref))
        .withStatusObserver(new TestStatusObserver[EventEnvelope[String]](statuses.ref) {
          override def offsetProgress(id: ProjectionId, envelope: EventEnvelope[String]): Unit =
            if (envelope.persistenceId == pid && envelope.sequenceNr == 2L)
              committed.ref ! Done
        })
      val ref = spawn(ProjectionBehavior(projection))
      try {
        // Without the hint the unrelated archived event would be first. With it, backtracking can still find
        // the same-pid predecessor, and the real handler must see the two events in sequence.
        val first = processed.receiveMessage().envelope
        (first.persistenceId, first.sequenceNr, first.event, first.timestamp) shouldBe
        ((pid, 1L, "predecessor", firstAt.toEpochMilli))
        val second = processed.receiveMessage().envelope
        (second.persistenceId, second.sequenceNr, second.event) shouldBe ((pid, 2L, "successor"))
        committed.expectMessage(Done)
        processed.awaitAssert {
          val stored = ProjectionManagement(system).getOffset[TimestampOffset](projectionId).futureValue
          stored.map(_.timestamp) shouldBe Some(secondAt)
          stored.map(_.seen) shouldBe Some(Map(pid -> 2L))
        }
      } finally stopProjection(ref)
    }

    "reject and retry an initial query offset gap outside backtracking" in {
      val entityType = nextEntityType()
      val pid = nextPid(entityType)
      val sliceRange = initialOffsetReadJournal.sliceRanges(1).head
      val projectionId = ProjectionId(UUID.randomUUID().toString, s"${sliceRange.min}-${sliceRange.max}")
      val initialAt = TestClock.nowMicros().instant().minusSeconds(30)
      val outsideBacktracking = initialAt.minusMillis(querySettings.backtrackingWindow.toMillis)
        .minusMillis(querySettings.backtrackingBehindCurrentTime.toMillis).minusSeconds(60)
      writeEvent(pid, 1L, outsideBacktracking, "retained-predecessor")
      writeEvent(pid, 2L, initialAt.plusMillis(1L), "successor")
      val initial = TimestampOffset(initialAt, Map.empty)
      val attempts = createTestProbe[TimestampOffset]()
      val failures = createTestProbe[Throwable]()
      val statuses = createTestProbe[TestStatusObserver.Status]()
      val handled = new AtomicInteger

      val source = EventSourcedProvider.eventsBySlices[String](
        system,
        initialOffsetReadJournal,
        entityType,
        sliceRange.min,
        sliceRange.max,
        () => {
          attempts.ref ! initial
          Future.successful(initial)
        })
      val projection = R2dbcProjection.exactlyOnce(
        projectionId,
        Some(projectionSettings),
        source,
        () =>
          new R2dbcHandler[EventEnvelope[String]] {
            override def process(session: R2dbcSession, envelope: EventEnvelope[String]): Future[Done] = {
              handled.incrementAndGet()
              Future.successful(Done)
            }
          })
        .withRestartBackoff(500.millis, 500.millis, 0.0, maxRestarts = 1)
        .withStatusObserver(new TestStatusObserver[EventEnvelope[String]](statuses.ref) {
          override def failed(id: ProjectionId, cause: Throwable): Unit = failures.ref ! cause
        })
      val ref = spawn(ProjectionBehavior(projection))
      try {
        // Both the original run and the retry must reject the exact gap, not silently start a new sequence.
        for (_ <- 1 to 2) {
          attempts.expectMessage(initial)
          val rejected = failures.expectMessageType[RejectedEnvelope]
          rejected.getMessage should include(s"persistenceId [$pid], seqNr [2]")
        }
        ProjectionManagement(system).getOffset[TimestampOffset](projectionId).futureValue shouldBe None
      } finally stopProjection(ref)
      handled.get() shouldBe 0
    }

    "accept unknown sequence number if previous is old" in {
      val entityType = nextEntityType()
      val pid1 = nextPid(entityType)
      val pid2 = nextPid(entityType)
      val pid3 = nextPid(entityType)

      val startTime = TestClock.nowMicros().instant()
      val oldTime = startTime.minus(projectionSettings.timeWindow).minusSeconds(60)
      writeEvent(pid1, 1L, startTime, "e1-1")

      val projectionName = UUID.randomUUID().toString
      val processedProbe = createTestProbe[Processed]()
      val projection = startProjections(entityType, projectionName, nrOfProjections = 1, processedProbe.ref).head

      processedProbe.receiveMessage().envelope.event shouldBe "e1-1"

      // old event for pid2, seqN3. will not be picked up by backtracking because outside time window
      writeEvent(pid2, 3L, oldTime, "e2-3")
      // pid2, seqNr 3 is unknown when receiving 4 so will lookup timestamp of 3
      // and accept 4 because 3 was older than time window
      writeEvent(pid2, 4L, startTime.plusMillis(1), "e2-4")
      processedProbe.receiveMessage().envelope.event shouldBe "e2-4"

      // pid3, seqNr 6 is unknown when receiving 7 so will lookup 6, but not found
      // and that will be accepted (could have been deleted)
      writeEvent(pid3, 7L, startTime.plusMillis(2), "e3-7")
      processedProbe.receiveMessage().envelope.event shouldBe "e3-7"

      // pid3, seqNr 8 is missing (knows 7) when receiving 9
      writeEvent(pid3, 9L, startTime.plusMillis(4), "e3-9")
      processedProbe.expectNoMessage(querySettings.refreshInterval + 2000.millis)

      // but backtracking can fill in the gaps, backtracking will pick up pid3 seqNr 8 and 9
      writeEvent(pid3, 8L, startTime.plusMillis(3), "e3-8")
      val possibleDelay =
        querySettings.backtrackingBehindCurrentTime + querySettings.refreshInterval +
        processedProbe.remainingOrDefault
      processedProbe.receiveMessage(possibleDelay).envelope.event shouldBe "e3-8"
      processedProbe.receiveMessage(possibleDelay).envelope.event shouldBe "e3-9"

      projection ! ProjectionBehavior.Stop
    }

  }

}
