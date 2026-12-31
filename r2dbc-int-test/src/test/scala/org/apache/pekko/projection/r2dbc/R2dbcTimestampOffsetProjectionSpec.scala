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
import java.time.{ Duration => JDuration }
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import scala.annotation.tailrec
import scala.collection.immutable
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._

import io.r2dbc.spi.R2dbcException

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.testkit.typed.TestException
import pekko.actor.testkit.typed.scaladsl.ActorTestKit
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.EventTimestampQuery
import pekko.persistence.query.typed.scaladsl.LoadEventQuery
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.typed.PersistenceId
import pekko.projection.BySlicesSourceProvider
import pekko.projection.HandlerRecoveryStrategy
import pekko.projection.ProjectionBehavior
import pekko.projection.ProjectionContext
import pekko.projection.ProjectionId
import pekko.projection.TestStatusObserver
import pekko.projection.TestStatusObserver.Err
import pekko.projection.TestStatusObserver.OffsetProgress
import pekko.projection.internal.AtLeastOnce
import pekko.projection.internal.NoopStatusObserver
import pekko.projection.internal.SingleHandlerStrategy
import pekko.projection.r2dbc.internal.OffsetPidSeqNr
import pekko.projection.r2dbc.internal.R2dbcOffsetStore
import pekko.projection.r2dbc.internal.R2dbcProjectionImpl
import pekko.projection.r2dbc.internal.h2.H2R2dbcOffsetStore
import pekko.projection.r2dbc.internal.mariadb.MariaDBR2dbcOffsetStore
import pekko.projection.r2dbc.internal.mysql.MySQLR2dbcOffsetStore
import pekko.projection.r2dbc.scaladsl.R2dbcHandler
import pekko.projection.r2dbc.scaladsl.R2dbcProjection
import pekko.projection.r2dbc.scaladsl.R2dbcSession
import pekko.projection.scaladsl.Handler
import pekko.projection.scaladsl.ProjectionManagement
import pekko.projection.scaladsl.SourceProvider
import pekko.projection.testkit.scaladsl.ProjectionTestKit
import pekko.projection.testkit.scaladsl.TestSourceProvider
import pekko.stream.scaladsl.FlowWithContext
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.TestSubscriber

import org.scalatest.wordspec.AnyWordSpecLike

import org.slf4j.LoggerFactory

import com.typesafe.config.ConfigFactory

object R2dbcTimestampOffsetProjectionSpec {

  final case class Envelope(id: String, seqNr: Long, message: String)

  /**
   * This variant of TestStatusObserver is useful when the incoming envelope is the original pekko projection
   * EventBySliceEnvelope, but we want to assert on [[Envelope]]. The original [[EventEnvelope]] has too many params
   * that are not so interesting for the test including the offset timestamp that would make the it harder to test.
   */
  class R2dbcTestStatusObserver(
      statusProbe: ActorRef[TestStatusObserver.Status],
      progressProbe: ActorRef[TestStatusObserver.OffsetProgress[Envelope]])
      extends TestStatusObserver[EventEnvelope[String]](statusProbe.ref) {
    override def offsetProgress(projectionId: ProjectionId, envelope: EventEnvelope[String]): Unit =
      progressProbe ! OffsetProgress(
        Envelope(envelope.persistenceId, envelope.sequenceNr, envelope.eventOption.getOrElse("None")))

    override def error(
        projectionId: ProjectionId,
        envelope: EventEnvelope[String],
        cause: Throwable,
        recoveryStrategy: HandlerRecoveryStrategy): Unit =
      statusProbe ! Err(
        Envelope(envelope.persistenceId, envelope.sequenceNr, envelope.eventOption.getOrElse("None")),
        cause)
  }

  class TestTimestampSourceProvider(
      envelopes: immutable.IndexedSeq[EventEnvelope[String]],
      testSourceProvider: TestSourceProvider[TimestampOffset, EventEnvelope[String]],
      override val maxSlice: Int)
      extends SourceProvider[TimestampOffset, EventEnvelope[String]]
      with BySlicesSourceProvider
      with EventTimestampQuery
      with LoadEventQuery {

    override def source(offset: () => Future[Option[TimestampOffset]]): Future[Source[EventEnvelope[String], NotUsed]] =
      testSourceProvider.source(offset)

    override def extractOffset(envelope: EventEnvelope[String]): TimestampOffset =
      testSourceProvider.extractOffset(envelope)

    override def extractCreationTime(envelope: EventEnvelope[String]): Long =
      testSourceProvider.extractCreationTime(envelope)

    override def minSlice: Int = 0

    override def timestampOf(persistenceId: String, sequenceNr: Long): Future[Option[Instant]] = {
      Future.successful(envelopes.collectFirst {
        case env
            if env.persistenceId == persistenceId && env.sequenceNr == sequenceNr &&
            env.offset
              .isInstanceOf[TimestampOffset] =>
          env.offset.asInstanceOf[TimestampOffset].timestamp
      })
    }

    override def loadEnvelope[Event](persistenceId: String, sequenceNr: Long): Future[EventEnvelope[Event]] = {
      envelopes.collectFirst {
        case env if env.persistenceId == persistenceId && env.sequenceNr == sequenceNr =>
          env.asInstanceOf[EventEnvelope[Event]]
      } match {
        case Some(env) => Future.successful(env)
        case None      =>
          Future.failed(
            new NoSuchElementException(
              s"Event with persistenceId [$persistenceId] and sequenceNr [$sequenceNr] not found."))
      }
    }
  }

}

class R2dbcTimestampOffsetProjectionSpec
    extends ScalaTestWithActorTestKit(TestConfig.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {
  import R2dbcOffsetStore.Pid
  import R2dbcOffsetStore.SeqNr
  import R2dbcProjectionSpec.ConcatStr
  import R2dbcProjectionSpec.TestRepository
  import R2dbcTimestampOffsetProjectionSpec._

  override def typedSystem: ActorSystem[?] = system
  private implicit val ec: ExecutionContext = system.executionContext

  private val logger = LoggerFactory.getLogger(getClass)
  private val settings = R2dbcProjectionSettings(testKit.system)
  private def createOffsetStore(
      projectionId: ProjectionId,
      sourceProvider: TestTimestampSourceProvider): R2dbcOffsetStore =
    R2dbcOffsetStore.fromConfig(projectionId, Some(sourceProvider), system, settings, r2dbcExecutor)(
      databaseExecutionContext)
  private val projectionTestKit = ProjectionTestKit(system)

  private def observeRecovery(onError: (EventEnvelope[String], Throwable) => Unit = (_, _) => ()) = {
    val status = createTestProbe[TestStatusObserver.Status]()
    val progress = createTestProbe[OffsetProgress[Envelope]]()
    val processed = new AtomicInteger
    val reported = new AtomicInteger
    val observer = new R2dbcTestStatusObserver(status.ref, progress.ref) {
      override def afterProcess(projectionId: ProjectionId, envelope: EventEnvelope[String]): Unit = {
        val _ = processed.incrementAndGet()
      }

      override def offsetProgress(projectionId: ProjectionId, envelope: EventEnvelope[String]): Unit = {
        reported.incrementAndGet()
        super.offsetProgress(projectionId, envelope)
      }

      override def error(
          projectionId: ProjectionId,
          envelope: EventEnvelope[String],
          cause: Throwable,
          recoveryStrategy: HandlerRecoveryStrategy): Unit = {
        onError(envelope, cause)
        super.error(projectionId, envelope, cause, recoveryStrategy)
      }
    }
    (observer, progress, processed, reported)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()

    Await.result(r2dbcExecutor.executeDdl("beforeAll createTable") { conn =>
        conn.createStatement(TestRepository.createTableSql(settings.dialect))
      }, 10.seconds)
    Await.result(
      r2dbcExecutor.updateOne("beforeAll delete")(_.createStatement(s"delete from ${TestRepository.table}")),
      10.seconds)
  }

  def createSourceProvider(
      envelopes: immutable.IndexedSeq[EventEnvelope[String]],
      complete: Boolean = true): TestTimestampSourceProvider = {
    val sp = TestSourceProvider[TimestampOffset, EventEnvelope[String]](
      Source(envelopes),
      _.offset.asInstanceOf[TimestampOffset])
      .withStartSourceFrom { (lastProcessedOffset, offset) =>
        offset.timestamp.isBefore(lastProcessedOffset.timestamp) ||
        (offset.timestamp == lastProcessedOffset.timestamp && offset.seen == lastProcessedOffset.seen)
      }
      .withAllowCompletion(complete)

    new TestTimestampSourceProvider(envelopes, sp, persistenceExt.numberOfSlices - 1)
  }

  def createBacktrackingSourceProvider(
      envelopes: immutable.IndexedSeq[EventEnvelope[String]],
      complete: Boolean = true): TestTimestampSourceProvider = {
    val sp = TestSourceProvider[TimestampOffset, EventEnvelope[String]](
      Source(envelopes),
      _.offset.asInstanceOf[TimestampOffset])
      .withStartSourceFrom { (_, _) => false } // include all
      .withAllowCompletion(complete)
    new TestTimestampSourceProvider(envelopes, sp, persistenceExt.numberOfSlices - 1)
  }

  private def offsetShouldBe[Offset](expected: Offset)(implicit offsetStore: R2dbcOffsetStore) = {
    val offset = offsetStore.readOffset[TimestampOffset]().futureValue
    offset shouldBe Some(expected.asInstanceOf[TimestampOffset].copy(readTimestamp = Instant.EPOCH))
  }

  private def offsetShouldBeEmpty()(implicit offsetStore: R2dbcOffsetStore) = {
    offsetStore.readOffset[TimestampOffset]().futureValue shouldBe empty
  }

  private def projectedValueShouldBe(expected: String)(implicit entityId: String) = {
    val opt = withRepo(_.findById(entityId)).futureValue.map(_.text)
    opt shouldBe Some(expected)
  }

  // TODO: extract this to some utility
  @tailrec private def eventuallyExpectError(sinkProbe: TestSubscriber.Probe[?]): Throwable = {
    sinkProbe.expectNextOrError() match {
      case Right(_)  => eventuallyExpectError(sinkProbe)
      case Left(exc) => exc
    }
  }

  private val concatHandlerFail4Msg = "fail on fourth envelope"

  private def withRepo[R](fun: TestRepository => Future[R]): Future[R] = {
    R2dbcSession.withSession(system, settings.useConnectionFactory) { session =>
      fun(TestRepository(session, settings))
    }
  }

  class ConcatHandler(failPredicate: EventEnvelope[String] => Boolean = _ => false)
      extends R2dbcHandler[EventEnvelope[String]] {

    private val logger = LoggerFactory.getLogger(getClass)
    private val _attempts = new AtomicInteger()
    def attempts: Int = _attempts.get

    override def process(session: R2dbcSession, envelope: EventEnvelope[String]): Future[Done] = {
      if (failPredicate(envelope)) {
        _attempts.incrementAndGet()
        throw TestException(concatHandlerFail4Msg + s" after $attempts attempts")
      } else {
        logger.debug(s"handling {}", envelope)
        TestRepository(session, settings).concatToText(envelope.persistenceId, envelope.event)
      }
    }

  }

  private val clock = TestClock.nowMicros()
  def tick(): TestClock = {
    clock.tick(JDuration.ofMillis(1))
    clock
  }

  def createEnvelope(pid: Pid, seqNr: SeqNr, timestamp: Instant, event: String): EventEnvelope[String] = {
    val entityType = PersistenceId.extractEntityType(pid)
    val slice = persistenceExt.sliceForPersistenceId(pid)
    EventEnvelope(
      TimestampOffset(timestamp, timestamp.plusMillis(1000), Map(pid -> seqNr)),
      pid,
      seqNr,
      event,
      timestamp.toEpochMilli,
      entityType,
      slice)
  }

  def backtrackingEnvelope(env: EventEnvelope[String]): EventEnvelope[String] =
    new EventEnvelope[String](
      env.offset,
      env.persistenceId,
      env.sequenceNr,
      eventOption = None,
      env.timestamp,
      env.eventMetadata,
      env.entityType,
      env.slice,
      env.filtered,
      source = EnvelopeOrigin.SourceBacktracking)

  def createEnvelopes(pid: Pid, numberOfEvents: Int): immutable.IndexedSeq[EventEnvelope[String]] = {
    (1 to numberOfEvents).map { n =>
      createEnvelope(pid, n, tick().instant(), s"e$n")
    }
  }

  def createEnvelopesWithDuplicates(pid1: Pid, pid2: Pid): Vector[EventEnvelope[String]] = {
    val startTime = TestClock.nowMicros().instant()

    Vector(
      createEnvelope(pid1, 1, startTime, "e1-1"),
      createEnvelope(pid1, 2, startTime.plusMillis(1), "e1-2"),
      createEnvelope(pid2, 1, startTime.plusMillis(2), "e2-1"),
      createEnvelope(pid1, 3, startTime.plusMillis(4), "e1-3"),
      // pid1-3 is emitted before pid2-2 even though pid2-2 timestamp is earlier,
      // from backtracking query previous events are emitted again, including the missing pid2-2
      createEnvelope(pid1, 1, startTime, "e1-1"),
      createEnvelope(pid1, 2, startTime.plusMillis(1), "e1-2"),
      createEnvelope(pid2, 1, startTime.plusMillis(2), "e2-1"),
      // now it pid2-2 is included
      createEnvelope(pid2, 2, startTime.plusMillis(3), "e2-2"),
      createEnvelope(pid1, 3, startTime.plusMillis(4), "e1-3"),
      // and then some normal again
      createEnvelope(pid1, 4, startTime.plusMillis(5), "e1-4"),
      createEnvelope(pid2, 3, startTime.plusMillis(6), "e2-3"))
  }

  def createEnvelopesUnknownSequenceNumbers(startTime: Instant, pid1: Pid, pid2: Pid): Vector[EventEnvelope[String]] = {
    Vector(
      createEnvelope(pid1, 1, startTime, "e1-1"),
      createEnvelope(pid1, 2, startTime.plusMillis(1), "e1-2"),
      createEnvelope(pid2, 1, startTime.plusMillis(2), "e2-1"),
      // pid2 seqNr 2 missing, will reject 3
      createEnvelope(pid2, 3, startTime.plusMillis(4), "e2-3"),
      createEnvelope(pid1, 3, startTime.plusMillis(5), "e1-3"),
      // pid1 seqNr 4 missing, will reject 5
      createEnvelope(pid1, 5, startTime.plusMillis(7), "e1-5"))
  }

  def createEnvelopesBacktrackingUnknownSequenceNumbers(
      startTime: Instant,
      pid1: Pid,
      pid2: Pid): Vector[EventEnvelope[String]] = {
    Vector(
      // may also contain some duplicates
      createEnvelope(pid1, 2, startTime.plusMillis(1), "e1-2"),
      createEnvelope(pid2, 2, startTime.plusMillis(3), "e2-2"),
      createEnvelope(pid2, 3, startTime.plusMillis(4), "e2-3"),
      createEnvelope(pid1, 3, startTime.plusMillis(5), "e1-3"),
      createEnvelope(pid1, 4, startTime.plusMillis(6), "e1-4"),
      createEnvelope(pid1, 5, startTime.plusMillis(7), "e1-5"),
      createEnvelope(pid2, 4, startTime.plusMillis(8), "e2-4"),
      createEnvelope(pid1, 6, startTime.plusMillis(9), "e1-6"))
  }

  def groupedHandler(probe: ActorRef[String]): R2dbcHandler[Seq[EventEnvelope[String]]] = {
    R2dbcHandler[Seq[EventEnvelope[String]]] { (session, envelopes) =>
      probe ! "called"
      if (envelopes.isEmpty)
        Future.successful(Done)
      else {
        val repo = TestRepository(session, settings)
        val results = envelopes.groupBy(_.persistenceId).map {
          case (pid, envs) =>
            repo.findById(pid).flatMap { existing =>
              val newConcatStr = envs.foldLeft(existing.getOrElse(ConcatStr(pid, ""))) { (acc, env) =>
                acc.concat(env.event)
              }
              repo.update(pid, newConcatStr.text)
            }
        }
        Future.sequence(results).map(_ => Done)
      }
    }
  }

  def markAsFilteredEvent[A](env: EventEnvelope[A]): EventEnvelope[A] = {
    new EventEnvelope[A](
      env.offset,
      env.persistenceId,
      env.sequenceNr,
      env.eventOption,
      env.timestamp,
      env.eventMetadata,
      env.entityType,
      env.slice,
      filtered = true,
      env.source)
  }

  "A R2DBC exactly-once projection with TimestampOffset" must {

    "persist projection and offset in the same write operation (transactional)" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()

      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val projection =
        R2dbcProjection.exactlyOnce(projectionId, Some(settings), sourceProvider, handler = () => new ConcatHandler)

      offsetShouldBeEmpty()
      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1|e2|e3|e4|e5|e6")
      }
      offsetShouldBe(envelopes.last.offset)
    }

    "skip failing events when using RecoveryStrategy.skip" in {
      implicit val pid1 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid1, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val bogusEventHandler = new ConcatHandler(_.sequenceNr == 4)

      val projectionFailing =
        R2dbcProjection
          .exactlyOnce(projectionId, Some(settings), sourceProvider, handler = () => bogusEventHandler)
          .withRecoveryStrategy(HandlerRecoveryStrategy.skip)

      offsetShouldBeEmpty()
      projectionTestKit.run(projectionFailing) {
        projectedValueShouldBe("e1|e2|e3|e5|e6")
      }
      offsetShouldBe(envelopes.last.offset)
    }

    "store offset for failing events when using RecoveryStrategy.skip" in {
      implicit val pid1 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid1, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val bogusEventHandler = new ConcatHandler(_.sequenceNr == 6)

      val projectionFailing =
        R2dbcProjection
          .exactlyOnce(projectionId, Some(settings), sourceProvider, handler = () => bogusEventHandler)
          .withRecoveryStrategy(HandlerRecoveryStrategy.skip)

      offsetShouldBeEmpty()
      projectionTestKit.run(projectionFailing) {
        projectedValueShouldBe("e1|e2|e3|e4|e5")
        // must be verified before the projection is stopped, because stopping it aborts the recovery
        // of the last event, and then the offset of the skipped event isn't stored
        offsetShouldBe(envelopes.last.offset)
      }
    }

    List(false, true).foreach { grouped =>
      val name = if (grouped) "grouped" else "exactly-once"
      s"store offset of failing events when RecoveryStrategy.skip is defined in config for $name projection" in {
        val pid = UUID.randomUUID().toString
        val projectionId = genRandomProjectionId()
        val envelopes = createEnvelopes(pid, 5)
        val sourceProvider = createSourceProvider(envelopes)
        val handled = new StringBuffer()

        def process(envelope: EventEnvelope[String]): Future[Done] =
          if (envelope.sequenceNr == 2 || envelope.sequenceNr == 5)
            Future.failed(TestException(s"failed to process event '${envelope.sequenceNr}'"))
          else {
            handled.append(envelope.event).append("|")
            Future.successful(Done)
          }

        // no withRecoveryStrategy
        val projection =
          if (grouped)
            R2dbcProjection
              .groupedWithin(
                projectionId,
                Some(settings),
                sourceProvider,
                handler = () => R2dbcHandler[Seq[EventEnvelope[String]]]((_, group) => process(group.head)))
              .withGroup(1, 1.minute)
          else
            R2dbcProjection.exactlyOnce(
              projectionId,
              Some(settings),
              sourceProvider,
              handler = () => R2dbcHandler[EventEnvelope[String]]((_, envelope) => process(envelope)))

        // the default recovery strategy is taken from the system that runs the projection
        val skipTestKit = ActorTestKit(
          "R2dbcTimestampOffsetProjectionSpec-skip",
          ConfigFactory
            .parseString("pekko.projection.recovery-strategy.strategy = skip")
            .withFallback(system.settings.config))
        try {
          ProjectionTestKit(skipTestKit.system).run(projection) {
            handled.toString shouldBe "e1|e3|e4|"
            val reopened = createOffsetStore(projectionId, sourceProvider)
            reopened.readOffset[TimestampOffset]().futureValue.map(_.timestamp) shouldBe Some(
              envelopes.last.offset.asInstanceOf[TimestampOffset].timestamp)
            reopened.storedSeqNr(pid) shouldBe 5L
          }
        } finally skipTestKit.shutdownTestKit()
      }
    }

    List(false, true).foreach { grouped =>
      val name = if (grouped) "grouped" else "exactly-once"
      s"not store offset of a rejected envelope when using RecoveryStrategy.skip for $name projection" in {
        val pid = UUID.randomUUID().toString
        val projectionId = genRandomProjectionId()
        val envelopes = createEnvelopes(pid, 3)
        // seqNr 3 is first rejected because seqNr 2 is missing, and there is no replay support
        val input = Vector(envelopes(0), backtrackingEnvelope(envelopes(2)), envelopes(1), envelopes(2))
        val sourceProvider = createBacktrackingSourceProvider(input)
        val handled = new AtomicReference(Vector.empty[String])

        def process(envelope: EventEnvelope[String]): Future[Done] =
          if (envelope.sequenceNr == 1) Future.failed(TestException("failed to process event"))
          else {
            handled.updateAndGet(_ :+ envelope.event)
            Future.successful(Done)
          }

        val projection =
          if (grouped)
            R2dbcProjection
              .groupedWithin(
                projectionId,
                Some(settings),
                sourceProvider,
                handler = () => R2dbcHandler[Seq[EventEnvelope[String]]]((_, group) => process(group.head)))
              .withGroup(1, 1.minute)
              .withRecoveryStrategy(HandlerRecoveryStrategy.skip)
          else
            R2dbcProjection
              .exactlyOnce(
                projectionId,
                Some(settings),
                sourceProvider,
                handler = () => R2dbcHandler[EventEnvelope[String]]((_, envelope) => process(envelope)))
              .withRecoveryStrategy(HandlerRecoveryStrategy.skip)

        projectionTestKit.run(projection) {
          // seqNr 2 and 3 would be seen as duplicates if the offset of the rejected envelope had been stored
          handled.get() shouldBe Vector("e2", "e3")
          val reopened = createOffsetStore(projectionId, sourceProvider)
          reopened.readOffset[TimestampOffset]().futureValue
          reopened.storedSeqNr(pid) shouldBe 3L
        }
      }
    }

    "only store offsets of accepted envelopes when a group is skipped with RecoveryStrategy.skip" in {
      val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 3)
      // In the first group seqNr 1 is accepted and seqNr 3 is rejected because seqNr 2 is missing.
      val input = Vector(envelopes(0), envelopes(2), envelopes(1), envelopes(2))
      val sourceProvider = createBacktrackingSourceProvider(input)
      val handled = new AtomicReference(Vector.empty[String])

      val projection =
        R2dbcProjection
          .groupedWithin(
            projectionId,
            Some(settings),
            sourceProvider,
            handler = () =>
              R2dbcHandler[Seq[EventEnvelope[String]]] { (_, group) =>
                if (group.exists(_.sequenceNr == 1)) Future.failed(TestException("failed to process group"))
                else {
                  handled.updateAndGet(_ ++ group.map(_.event))
                  Future.successful(Done)
                }
              })
          .withGroup(2, 1.minute)
          .withRecoveryStrategy(HandlerRecoveryStrategy.skip)

      projectionTestKit.run(projection) {
        // seqNr 2 and 3 would be seen as duplicates if the offset of the rejected envelope had been stored
        handled.get() shouldBe Vector("e2", "e3")
        val reopened = createOffsetStore(projectionId, sourceProvider)
        reopened.readOffset[TimestampOffset]().futureValue
        reopened.storedSeqNr(pid) shouldBe 3L
      }
    }

    "store offsets of accepted envelopes when a group is skipped because of a rejected backtracking envelope" in {
      val Seq(a, b, c, d) = (1 to 4).map(_ => UUID.randomUUID().toString)
      def env(pid: Pid, name: String, seqNr: Long): EventEnvelope[String] =
        createEnvelope(pid, seqNr, tick().instant(), s"$name$seqNr")
      val projectionId = genRandomProjectionId()
      val live = Vector(env(a, "a", 1), env(b, "b", 1), env(c, "c", 1), env(d, "d", 1))
      // b2 is missing, and there is no replay support. In groups of 2 that is [a2, b3] [a3, c2] [c3, d2] [d3, a4]
      val fromBacktracking = Vector(
        env(a, "a", 2),
        env(b, "b", 3),
        env(a, "a", 3),
        env(c, "c", 2),
        env(c, "c", 3),
        env(d, "d", 2),
        env(d, "d", 3),
        env(a, "a", 4))
      val source = TestSourceProvider[TimestampOffset, EventEnvelope[String]](
        Source(live ++ fromBacktracking.map(backtrackingEnvelope)),
        _.offset.asInstanceOf[TimestampOffset])
        .withStartSourceFrom { (_, _) => false } // include all
        .withAllowCompletion(true)
      val sourceProvider =
        new TestTimestampSourceProvider(live ++ fromBacktracking, source, persistenceExt.numberOfSlices - 1)
      val handled = new AtomicReference(Vector.empty[String])

      val projection =
        R2dbcProjection
          .groupedWithin(
            projectionId,
            Some(settings),
            sourceProvider,
            handler = () =>
              R2dbcHandler[Seq[EventEnvelope[String]]] { (_, group) =>
                handled.updateAndGet(_ ++ group.map(_.event))
                Future.successful(Done)
              })
          .withGroup(2, 1.minute)
          .withRecoveryStrategy(HandlerRecoveryStrategy.skip)

      projectionTestKit.run(projection) {
        // The group [a2, b3] is skipped because of b3, after the accepted a2 was handled and its offset stored.
        // Otherwise the following groups would be rejected too, a3 and then c2 via [a3, c2], and so on.
        handled.get() shouldBe Vector("a1", "b1", "c1", "d1", "a2", "a3", "c2", "c3", "d2", "d3", "a4")
        val reopened = createOffsetStore(projectionId, sourceProvider)
        reopened.readOffset[TimestampOffset]().futureValue
        reopened.storedSeqNr(a) shouldBe 4L
        // the offset of the rejected b3 is not stored
        reopened.storedSeqNr(b) shouldBe 1L
        reopened.storedSeqNr(c) shouldBe 3L
        reopened.storedSeqNr(d) shouldBe 3L
      }
    }

    "handle the accepted envelopes of each group that is skipped because of a gap that is never filled" in {
      val Seq(a, b, c, d) = (1 to 4).map(_ => UUID.randomUUID().toString)
      def env(pid: Pid, name: String, seqNr: Long): EventEnvelope[String] =
        createEnvelope(pid, seqNr, tick().instant(), s"$name$seqNr")
      val projectionId = genRandomProjectionId()
      val live = Vector(env(a, "a", 1), env(b, "b", 1), env(c, "c", 1), env(d, "d", 1))
      // b2 is missing, and there is no replay support. In groups of 2 that is [a2, b3] [c2, b4] [d2, b5]
      val fromBacktracking =
        Vector(env(a, "a", 2), env(b, "b", 3), env(c, "c", 2), env(b, "b", 4), env(d, "d", 2), env(b, "b", 5))
      val source = TestSourceProvider[TimestampOffset, EventEnvelope[String]](
        Source(live ++ fromBacktracking.map(backtrackingEnvelope)),
        _.offset.asInstanceOf[TimestampOffset])
        .withStartSourceFrom { (_, _) => false } // include all
        .withAllowCompletion(true)
      val sourceProvider =
        new TestTimestampSourceProvider(live ++ fromBacktracking, source, persistenceExt.numberOfSlices - 1)
      val handled = new AtomicReference(Vector.empty[String])

      val projection =
        R2dbcProjection
          .groupedWithin(
            projectionId,
            Some(settings),
            sourceProvider,
            handler = () =>
              R2dbcHandler[Seq[EventEnvelope[String]]] { (_, group) =>
                handled.updateAndGet(_ ++ group.map(_.event))
                Future.successful(Done)
              })
          .withGroup(2, 1.minute)
          .withRecoveryStrategy(HandlerRecoveryStrategy.skip)

      projectionTestKit.run(projection) {
        // Every group from backtracking has a rejected envelope of b and is skipped. The accepted envelope of each
        // group is handled before that.
        handled.get() shouldBe Vector("a1", "b1", "c1", "d1", "a2", "c2", "d2")
        val reopened = createOffsetStore(projectionId, sourceProvider)
        reopened.readOffset[TimestampOffset]().futureValue
        reopened.storedSeqNr(a) shouldBe 2L
        // the offsets of the rejected b3, b4 and b5 are not stored
        reopened.storedSeqNr(b) shouldBe 1L
        reopened.storedSeqNr(c) shouldBe 2L
        reopened.storedSeqNr(d) shouldBe 2L
      }
    }

    "store offsets of accepted envelopes when a group is skipped because an envelope could not be loaded" in {
      val Seq(a, b, c, d) = (1 to 4).map(_ => UUID.randomUUID().toString)
      def env(pid: Pid, name: String, seqNr: Long): EventEnvelope[String] =
        createEnvelope(pid, seqNr, tick().instant(), s"$name$seqNr")
      val projectionId = genRandomProjectionId()
      val live = Vector(env(a, "a", 1), env(b, "b", 1), env(c, "c", 1), env(d, "d", 1))
      // No event is missing, but a2 can't be loaded. In groups of 2 that is [a2, b2] [b3, c2] [b4, c3] [d2, c4]
      val fromBacktracking = Vector(
        env(a, "a", 2),
        env(b, "b", 2),
        env(b, "b", 3),
        env(c, "c", 2),
        env(b, "b", 4),
        env(c, "c", 3),
        env(d, "d", 2),
        env(c, "c", 4))
      val source = TestSourceProvider[TimestampOffset, EventEnvelope[String]](
        Source(live ++ fromBacktracking.map(backtrackingEnvelope)),
        _.offset.asInstanceOf[TimestampOffset])
        .withStartSourceFrom { (_, _) => false } // include all
        .withAllowCompletion(true)
      val sourceProvider =
        new TestTimestampSourceProvider(live ++ fromBacktracking, source, persistenceExt.numberOfSlices - 1) {
          override def loadEnvelope[Event](persistenceId: String, sequenceNr: Long): Future[EventEnvelope[Event]] =
            if (persistenceId == a && sequenceNr == 2) Future.failed(TestException("failed to load a2"))
            else super.loadEnvelope(persistenceId, sequenceNr)
        }
      val handled = new AtomicReference(Vector.empty[String])

      val projection =
        R2dbcProjection
          .groupedWithin(
            projectionId,
            Some(settings),
            sourceProvider,
            handler = () =>
              R2dbcHandler[Seq[EventEnvelope[String]]] { (_, group) =>
                handled.updateAndGet(_ ++ group.map(_.event))
                Future.successful(Done)
              })
          .withGroup(2, 1.minute)
          .withRecoveryStrategy(HandlerRecoveryStrategy.skip)

      projectionTestKit.run(projection) {
        // The group [a2, b2] is skipped. The following groups would be rejected if the offset of b2 had not been
        // stored, b3 and with it c2, then c3, and so on.
        handled.get() shouldBe Vector("a1", "b1", "c1", "d1", "b3", "c2", "b4", "c3", "d2", "c4")
        val reopened = createOffsetStore(projectionId, sourceProvider)
        reopened.readOffset[TimestampOffset]().futureValue
        reopened.storedSeqNr(a) shouldBe 2L
        reopened.storedSeqNr(b) shouldBe 4L
        reopened.storedSeqNr(c) shouldBe 4L
        reopened.storedSeqNr(d) shouldBe 2L
      }
    }

    "skip failing events after retrying when using RecoveryStrategy.retryAndSkip" in {
      implicit val pid1 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid1, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val statusProbe = createTestProbe[TestStatusObserver.Status]()
      val progressProbe = createTestProbe[TestStatusObserver.OffsetProgress[Envelope]]()
      val statusObserver = new R2dbcTestStatusObserver(statusProbe.ref, progressProbe.ref)
      val bogusEventHandler = new ConcatHandler(_.sequenceNr == 4)

      val projectionFailing =
        R2dbcProjection
          .exactlyOnce(projectionId, Some(settings), sourceProvider, handler = () => bogusEventHandler)
          .withRecoveryStrategy(HandlerRecoveryStrategy.retryAndSkip(3, 10.millis))
          .withStatusObserver(statusObserver)

      offsetShouldBeEmpty()
      projectionTestKit.run(projectionFailing) {
        projectedValueShouldBe("e1|e2|e3|e5|e6")
      }

      // 1 + 3 => 1 original attempt and 3 retries
      bogusEventHandler.attempts shouldBe 1 + 3

      val someTestException = TestException("err")
      statusProbe.expectMessage(TestStatusObserver.Err(Envelope(pid1, 4, "e4"), someTestException))
      statusProbe.expectMessage(TestStatusObserver.Err(Envelope(pid1, 4, "e4"), someTestException))
      statusProbe.expectMessage(TestStatusObserver.Err(Envelope(pid1, 4, "e4"), someTestException))
      statusProbe.expectMessage(TestStatusObserver.Err(Envelope(pid1, 4, "e4"), someTestException))
      statusProbe.expectNoMessage()
      progressProbe.expectMessage(TestStatusObserver.OffsetProgress(Envelope(pid1, 1, "e1")))
      progressProbe.expectMessage(TestStatusObserver.OffsetProgress(Envelope(pid1, 2, "e2")))
      progressProbe.expectMessage(TestStatusObserver.OffsetProgress(Envelope(pid1, 3, "e3")))
      // Offset 4 is stored even though it failed and was skipped
      progressProbe.expectMessage(TestStatusObserver.OffsetProgress(Envelope(pid1, 4, "e4")))
      progressProbe.expectMessage(TestStatusObserver.OffsetProgress(Envelope(pid1, 5, "e5")))
      progressProbe.expectMessage(TestStatusObserver.OffsetProgress(Envelope(pid1, 6, "e6")))

      offsetShouldBe(envelopes.last.offset)
    }

    "fail after retrying when using RecoveryStrategy.retryAndFail" in {
      implicit val pid1 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid1, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val bogusEventHandler = new ConcatHandler(_.sequenceNr == 4)

      val projectionFailing =
        R2dbcProjection
          .exactlyOnce(projectionId, Some(settings), sourceProvider, handler = () => bogusEventHandler)
          .withRecoveryStrategy(HandlerRecoveryStrategy.retryAndFail(3, 10.millis))

      offsetShouldBeEmpty()
      projectionTestKit.runWithTestSink(projectionFailing) { sinkProbe =>
        sinkProbe.request(1000)
        eventuallyExpectError(sinkProbe).getMessage should startWith(concatHandlerFail4Msg)
      }
      projectedValueShouldBe("e1|e2|e3")
      // 1 + 3 => 1 original attempt and 3 retries
      bogusEventHandler.attempts shouldBe 1 + 3

      offsetShouldBe(envelopes(2).offset) // <- offset is from e3
    }

    "restart from previous offset - fail with throwing an exception" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      def exactlyOnceProjection(failWhen: EventEnvelope[String] => Boolean = _ => false) = {
        R2dbcProjection.exactlyOnce(
          projectionId,
          Some(settings),
          sourceProvider,
          handler = () => new ConcatHandler(failWhen))
      }

      offsetShouldBeEmpty()
      projectionTestKit.runWithTestSink(exactlyOnceProjection(_.sequenceNr == 4)) { sinkProbe =>
        sinkProbe.request(1000)
        eventuallyExpectError(sinkProbe).getMessage should startWith(concatHandlerFail4Msg)
      }
      projectedValueShouldBe("e1|e2|e3")
      offsetShouldBe(envelopes(2).offset)

      // re-run projection without failing function
      projectionTestKit.run(exactlyOnceProjection()) {
        projectedValueShouldBe("e1|e2|e3|e4|e5|e6")
      }
      offsetShouldBe(envelopes.last.offset)
    }

    "filter out duplicates" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopesWithDuplicates(pid1, pid2)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val projection =
        R2dbcProjection.exactlyOnce(projectionId, Some(settings), sourceProvider, handler = () => new ConcatHandler)

      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1-1|e1-2|e1-3|e1-4")(pid1)
        projectedValueShouldBe("e2-1|e2-2|e2-3")(pid2)
      }
      offsetShouldBe(envelopes.last.offset)
    }

    "filter out unknown sequence numbers" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()

      val startTime = TestClock.nowMicros().instant()
      val envelopes1 = createEnvelopesUnknownSequenceNumbers(startTime, pid1, pid2)
      val sourceProvider1 = createSourceProvider(envelopes1)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider1)

      val projection1 =
        R2dbcProjection.exactlyOnce(projectionId, Some(settings), sourceProvider1, handler = () => new ConcatHandler)

      projectionTestKit.run(projection1) {
        projectedValueShouldBe("e1-1|e1-2|e1-3")(pid1)
        projectedValueShouldBe("e2-1")(pid2)
      }
      offsetShouldBe(envelopes1.collectFirst { case env if env.event == "e1-3" => env.offset }.get)

      // simulate backtracking
      logger.debug("Starting backtracking")
      val envelopes2 = createEnvelopesBacktrackingUnknownSequenceNumbers(startTime, pid1, pid2)
      val sourceProvider2 = createBacktrackingSourceProvider(envelopes2)
      val projection2 =
        R2dbcProjection.exactlyOnce(projectionId, Some(settings), sourceProvider2, handler = () => new ConcatHandler)

      projectionTestKit.run(projection2) {
        projectedValueShouldBe("e1-1|e1-2|e1-3|e1-4|e1-5|e1-6")(pid1)
        projectedValueShouldBe("e2-1|e2-2|e2-3|e2-4")(pid2)
      }
      offsetShouldBe(envelopes2.last.offset)
    }

    "be able to skip envelopes but still store offset" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()

      val envelopes = createEnvelopes(pid, 6).map { env =>
        if (env.event == "e3" || env.event == "e4" || env.event == "e6")
          markAsFilteredEvent(env)
        else
          env
      }
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val projection =
        R2dbcProjection.exactlyOnce(projectionId, Some(settings), sourceProvider, handler = () => new ConcatHandler)

      offsetShouldBeEmpty()
      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1|e2|e5")
        // the offset of the filtered e6 is stored on its own, after the transaction of e5, so the projection must
        // still be running until that offset has been stored
        offsetShouldBe(envelopes.last.offset)
      }
    }

  }

  "A R2DBC grouped projection with TimestampOffset" must {
    "persist projection and offset in the same write operation (transactional)" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val handlerProbe = createTestProbe[String]("calls-to-handler")

      val projection =
        R2dbcProjection
          .groupedWithin(projectionId, Some(settings), sourceProvider, handler = () => groupedHandler(handlerProbe.ref))
          .withGroup(3, 3.seconds)

      offsetShouldBeEmpty()
      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1|e2|e3|e4|e5|e6")
      }

      // handler probe is called twice
      handlerProbe.expectMessage("called")
      handlerProbe.expectMessage("called")

      offsetShouldBe(envelopes.last.offset)
    }

    "filter duplicates" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopesWithDuplicates(pid1, pid2)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val handlerProbe = createTestProbe[String]("calls-to-handler")

      val projection =
        R2dbcProjection
          .groupedWithin(projectionId, Some(settings), sourceProvider, handler = () => groupedHandler(handlerProbe.ref))
          .withGroup(3, 3.seconds)

      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1-1|e1-2|e1-3|e1-4")(pid1)
        projectedValueShouldBe("e2-1|e2-2|e2-3")(pid2)
      }

      // handler probe is called twice
      handlerProbe.expectMessage("called")
      handlerProbe.expectMessage("called")

      offsetShouldBe(envelopes.last.offset)
    }

    "filter out unknown sequence numbers" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()

      val startTime = TestClock.nowMicros().instant()
      val envelopes1 = createEnvelopesUnknownSequenceNumbers(startTime, pid1, pid2)
      val sourceProvider1 = createBacktrackingSourceProvider(envelopes1)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider1)

      val handlerProbe = createTestProbe[String]()

      val projection1 =
        R2dbcProjection
          .groupedWithin(
            projectionId,
            Some(settings),
            sourceProvider1,
            handler = () => groupedHandler(handlerProbe.ref))
          .withGroup(3, 3.seconds)

      projectionTestKit.run(projection1) {
        projectedValueShouldBe("e1-1|e1-2|e1-3")(pid1)
        projectedValueShouldBe("e2-1")(pid2)
      }
      offsetShouldBe(envelopes1.collectFirst { case env if env.event == "e1-3" => env.offset }.get)

      // simulate backtracking
      logger.debug("Starting backtracking")
      val envelopes2 = createEnvelopesBacktrackingUnknownSequenceNumbers(startTime, pid1, pid2)
      val sourceProvider2 = createBacktrackingSourceProvider(envelopes2)
      val projection2 =
        R2dbcProjection
          .groupedWithin(
            projectionId,
            Some(settings),
            sourceProvider2,
            handler = () => groupedHandler(handlerProbe.ref))
          .withGroup(3, 3.seconds)

      projectionTestKit.run(projection2) {
        projectedValueShouldBe("e1-1|e1-2|e1-3|e1-4|e1-5|e1-6")(pid1)
        projectedValueShouldBe("e2-1|e2-2|e2-3|e2-4")(pid2)
      }
      offsetShouldBe(envelopes2.last.offset)
    }

    "be able to skip envelopes but still store offset" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6).map { env =>
        if (env.event == "e3" || env.event == "e4" || env.event == "e6")
          markAsFilteredEvent(env)
        else
          env
      }
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val handlerProbe = createTestProbe[String]("calls-to-handler")

      val projection =
        R2dbcProjection
          .groupedWithin(projectionId, Some(settings), sourceProvider, handler = () => groupedHandler(handlerProbe.ref))
          .withGroup(3, 3.seconds)

      offsetShouldBeEmpty()
      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1|e2|e5")
      }

      // handler probe is called twice
      handlerProbe.expectMessage("called")
      handlerProbe.expectMessage("called")

      offsetShouldBe(envelopes.last.offset)
    }

    "handle grouped async projection" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val result = new StringBuffer()

      def handler(): Handler[Seq[EventEnvelope[String]]] =
        new Handler[Seq[EventEnvelope[String]]] {
          override def process(envelopes: Seq[EventEnvelope[String]]): Future[Done] = {
            Future {
              envelopes.foreach(env => result.append(env.event).append("|"))
            }.map(_ => Done)
          }
        }

      val projection =
        R2dbcProjection
          .groupedWithinAsync(projectionId, Some(settings), sourceProvider, handler = () => handler())
          .withGroup(2, 3.seconds)

      offsetShouldBeEmpty()
      projectionTestKit.run(projection) {
        result.toString shouldBe "e1|e2|e3|e4|e5|e6|"
      }

      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "persist the latest sequence number for each persistence id in an async group" in {
      val projectionId = genRandomProjectionId()
      val firstPid = "entity|a"
      val secondPid = "entity|b"
      val start = TestClock.nowMicros().instant()
      val envelopes = Vector(
        createEnvelope(firstPid, 1, start, "a1"),
        createEnvelope(secondPid, 1, start.plusMillis(1), "b1"),
        createEnvelope(firstPid, 2, start.plusMillis(2), "a2"))
      val sourceProvider = createSourceProvider(envelopes)
      val projection = R2dbcProjection
        .groupedWithinAsync(
          projectionId,
          Some(settings),
          sourceProvider,
          handler = () => Handler[Seq[EventEnvelope[String]]](_ => Future.successful(Done)))
        .withGroup(envelopes.size, 1.minute)

      projectionTestKit.runWithTestSink(projection) { sink =>
        sink.request(2).expectNext(Done).expectComplete()
      }

      // A correct final offset alone would not detect a lost checkpoint for the other persistence id.
      val reopened = createOffsetStore(projectionId, sourceProvider)
      reopened.readOffset[TimestampOffset]().futureValue.map(_.timestamp) shouldBe Some(start.plusMillis(2))
      reopened.storedSeqNr(firstPid) shouldBe 2L
      reopened.storedSeqNr(secondPid) shouldBe 1L
    }

    List(
      ("skip", HandlerRecoveryStrategy.skip, 1),
      ("retry-and-skip", HandlerRecoveryStrategy.retryAndSkip(1, 10.millis), 2)).foreach {
      case (name, strategy, expectedAttempts) =>
        s"persist accepted offsets before restarting a grouped async projection after $name" in {
          val projectionId = genRandomProjectionId()
          val firstPid = "entity|a"
          val filteredPid = "entity|b"
          val missingPid = "entity|c"
          val start = TestClock.nowMicros().instant()
          val firstHandled = createEnvelope(firstPid, 1, start, "a1")
          val envelopes = Vector(
            createEnvelope(missingPid, 3, start.minusMillis(1), "c3"),
            backtrackingEnvelope(firstHandled),
            markAsFilteredEvent(createEnvelope(filteredPid, 1, start.plusMillis(1), "b1")),
            createEnvelope(firstPid, 2, start.plusMillis(2), "a2"),
            createEnvelope(missingPid, 4, start.plusMillis(3), "c4"))
          val input = TestSourceProvider[TimestampOffset, EventEnvelope[String]](
            Source(envelopes),
            _.offset.asInstanceOf[TimestampOffset]).withAllowCompletion(true)
          val sourceProvider =
            new TestTimestampSourceProvider(Vector(firstHandled), input, persistenceExt.numberOfSlices - 1)
          val seed = TimestampOffset(start.minusMillis(2), Instant.EPOCH, Map(missingPid -> 1L))
          createOffsetStore(projectionId, sourceProvider)
            .saveOffset(OffsetPidSeqNr(seed, missingPid, 1L))
            .futureValue shouldBe Done

          val attempts = new AtomicInteger
          val failedGroup = createTestProbe[Seq[String]]()
          val failure = TestException("failed group")
          val errors = createTestProbe[(EventEnvelope[String], Throwable)]()
          val errorCount = new AtomicInteger
          val (observer, progress, processed, reported) = observeRecovery { (envelope, cause) =>
            errorCount.incrementAndGet()
            errors.ref ! (envelope -> cause)
          }
          val projection = R2dbcProjection
            .groupedWithinAsync(
              projectionId,
              Some(settings),
              sourceProvider,
              handler = () =>
                Handler[Seq[EventEnvelope[String]]] { batch =>
                  attempts.incrementAndGet()
                  failedGroup.ref ! batch.map(_.event)
                  if (expectedAttempts == 1) throw failure
                  else Future.failed(failure)
                })
            .withGroup(envelopes.size, 1.minute)
            .withRecoveryStrategy(strategy)
            .withStatusObserver(observer)

          projectionTestKit.runWithTestSink(projection) { sink =>
            sink.request(2).expectNext(Done).expectComplete()
          }
          failedGroup.receiveMessages(expectedAttempts).foreach(_ shouldBe Seq("a1", "a2"))
          attempts.get() shouldBe expectedAttempts
          errors.receiveMessages(expectedAttempts).foreach { case (envelope, cause) =>
            (envelope should be).theSameInstanceAs(firstHandled)
            (cause should be).theSameInstanceAs(failure)
          }
          errorCount.get() shouldBe expectedAttempts
          progress.expectMessage(OffsetProgress(Envelope(firstPid, 2, "a2")))
          reported.get() shouldBe 1
          processed.get() shouldBe 0

          val reopened = createOffsetStore(projectionId, sourceProvider)
          reopened.readOffset[TimestampOffset]().futureValue.map(_.timestamp) shouldBe Some(start.plusMillis(2))
          reopened.storedSeqNr(firstPid) shouldBe 2L
          reopened.storedSeqNr(filteredPid) shouldBe 1L
          reopened.storedSeqNr(missingPid) shouldBe 1L

          // Replay even the old timestamps so the restarted projection itself must reject duplicates.
          val replayed = envelopes ++ Vector(
            createEnvelope(firstPid, 3, start.plusMillis(4), "a3"),
            createEnvelope(filteredPid, 2, start.plusMillis(5), "b2"),
            createEnvelope(missingPid, 2, start.plusMillis(6), "c2"))
          val resumedGroup = createTestProbe[Seq[String]]()
          val restarted = R2dbcProjection
            .groupedWithinAsync(
              projectionId,
              Some(settings),
              createBacktrackingSourceProvider(replayed),
              handler = () =>
                Handler[Seq[EventEnvelope[String]]] { batch =>
                  resumedGroup.ref ! batch.map(_.event)
                  Future.successful(Done)
                })
            .withGroup(replayed.size, 1.minute)

          projectionTestKit.runWithTestSink(restarted) { sink =>
            sink.request(2).expectNext(Done).expectComplete()
          }
          resumedGroup.expectMessage(Seq("a3", "b2", "c2"))
        }
    }

    List(false, true).foreach { failWhileLoading =>
      val outcome = if (failWhileLoading) "fail without skipping a query error" else "reuse the loaded group on retry"
      s"verify grouped async recovery can $outcome" in {
        val projectionId = genRandomProjectionId()
        val pid = "entity|retry"
        val start = TestClock.nowMicros().instant()
        val envelope = createEnvelope(pid, 1, start, "e1")
        val source = TestSourceProvider[TimestampOffset, EventEnvelope[String]](
          Source.single(backtrackingEnvelope(envelope)),
          _.offset.asInstanceOf[TimestampOffset]).withAllowCompletion(true)
        val failure = TestException("query or handler error")
        val loads = new AtomicInteger
        val sourceProvider =
          new TestTimestampSourceProvider(Vector(envelope), source, persistenceExt.numberOfSlices - 1) {
            override def loadEnvelope[Event](persistenceId: String, sequenceNr: Long): Future[EventEnvelope[Event]] = {
              loads.incrementAndGet()
              if (failWhileLoading) Future.failed(failure)
              else super.loadEnvelope[Event](persistenceId, sequenceNr)
            }
          }
        val calls = new AtomicInteger
        val (observer, progress, processed, reported) = observeRecovery()
        val projection = R2dbcProjection
          .groupedWithinAsync(
            projectionId,
            Some(settings),
            sourceProvider,
            handler = () =>
              Handler[Seq[EventEnvelope[String]]] { _ =>
                if (calls.incrementAndGet() == 1) Future.failed(failure)
                else Future.successful(Done)
              })
          .withGroup(1, 1.minute)
          .withRecoveryStrategy(HandlerRecoveryStrategy.retryAndSkip(1, 10.millis))
          .withStatusObserver(observer)

        projectionTestKit.runWithTestSink(projection) { sink =>
          sink.request(2)
          if (failWhileLoading) (sink.expectError() should be).theSameInstanceAs(failure)
          else sink.expectNext(Done).expectComplete()
        }

        loads.get() shouldBe 1
        val timestamp =
          createOffsetStore(projectionId, sourceProvider).readOffset[TimestampOffset]().futureValue.map(_.timestamp)
        if (failWhileLoading) {
          calls.get() shouldBe 0
          processed.get() shouldBe 0
          reported.get() shouldBe 0
          timestamp shouldBe None
        } else {
          calls.get() shouldBe 2
          processed.get() shouldBe 1
          progress.expectMessage(OffsetProgress(Envelope(pid, 1, "e1")))
          reported.get() shouldBe 1
          timestamp shouldBe Some(start)
        }
      }
    }

    "report only loaded, handled envelopes after a grouped async checkpoint commits" in {
      val projectionId = genRandomProjectionId()
      val pid = "entity|handled"
      val missingPid = "entity|missing"
      val filteredPid = "entity|filtered"
      val start = TestClock.nowMicros().instant()
      val first = createEnvelope(pid, 1, start, "a1")
      val envelopes = Vector(
        backtrackingEnvelope(first),
        createEnvelope(missingPid, 3, start.plusMillis(1), "c3"),
        createEnvelope(pid, 2, start.plusMillis(2), "a2"),
        markAsFilteredEvent(createEnvelope(filteredPid, 1, start.plusMillis(3), "b1")))
      val input = TestSourceProvider[TimestampOffset, EventEnvelope[String]](Source(envelopes),
        _.offset.asInstanceOf[TimestampOffset]).withAllowCompletion(true)
      val sourceProvider = new TestTimestampSourceProvider(Vector(first), input, persistenceExt.numberOfSlices - 1)
      val seed = TimestampOffset(start.minusMillis(1), Instant.EPOCH, Map(missingPid -> 1L))
      createOffsetStore(projectionId, sourceProvider)
        .saveOffset(OffsetPidSeqNr(seed, missingPid, 1L))
        .futureValue shouldBe Done

      val status = createTestProbe[TestStatusObserver.Status]()
      val progressed = createTestProbe[OffsetProgress[Envelope]]()
      val processed = createTestProbe[EventEnvelope[String]]()
      val processedCount = new AtomicInteger
      val observer = new R2dbcTestStatusObserver(status.ref, progressed.ref) {
        override def afterProcess(projectionId: ProjectionId, envelope: EventEnvelope[String]): Unit = {
          processedCount.incrementAndGet()
          processed.ref ! envelope
        }
      }
      val handled = createTestProbe[Seq[String]]()
      val projection = R2dbcProjection
        .groupedWithinAsync(
          projectionId,
          Some(settings),
          sourceProvider,
          handler = () =>
            Handler[Seq[EventEnvelope[String]]] { batch =>
              handled.ref ! batch.map(_.event)
              Future.successful(Done)
            })
        .withGroup(envelopes.size, 1.minute)
        .withStatusObserver(observer)

      projectionTestKit.runWithTestSink(projection) { sink =>
        sink.request(2).expectNext(Done).expectComplete()
      }

      handled.expectMessage(Seq("a1", "a2"))
      processedCount.get() shouldBe 2
      val observed = processed.receiveMessages(2)
      (observed.head should be).theSameInstanceAs(first)
      (observed.last should be).theSameInstanceAs(envelopes(2))
      progressed.expectMessage(OffsetProgress(Envelope(filteredPid, 1, "b1")))
      val reopened = createOffsetStore(projectionId, sourceProvider)
      reopened.readOffset[TimestampOffset]().futureValue.map(_.timestamp) shouldBe Some(start.plusMillis(3))
      reopened.storedSeqNr(pid) shouldBe 2L
      reopened.storedSeqNr(missingPid) shouldBe 1L
      reopened.storedSeqNr(filteredPid) shouldBe 1L
    }

    "drain the running group without checkpointing a buffered filtered group after stop" in {
      val projectionId = genRandomProjectionId()
      val pid = "entity|running"
      val filteredPid = "entity|buffered"
      val start = TestClock.nowMicros().instant()
      val envelopes = Vector(
        createEnvelope(pid, 1, start, "a1"),
        createEnvelope(pid, 2, start.plusMillis(1), "a2"),
        markAsFilteredEvent(createEnvelope(filteredPid, 1, start.plusMillis(2), "b1")))
      val sourceProvider = createSourceProvider(envelopes, complete = false)
      val status = createTestProbe[TestStatusObserver.Status]()
      val progressed = createTestProbe[OffsetProgress[Envelope]]()
      val tailSeen = createTestProbe[Done]()
      val observer = new R2dbcTestStatusObserver(status.ref, progressed.ref) {
        override def beforeProcess(projectionId: ProjectionId, envelope: EventEnvelope[String]): Unit =
          if (envelope.persistenceId == filteredPid) tailSeen.ref ! Done
      }
      val handling = createTestProbe[Seq[String]]()
      val handlerDone = Promise[Done]()
      val projection = R2dbcProjection
        .groupedWithinAsync(
          projectionId,
          Some(settings),
          sourceProvider,
          handler = () =>
            Handler[Seq[EventEnvelope[String]]] { batch =>
              handling.ref ! batch.map(_.event)
              handlerDone.future
            })
        .withGroup(2, 1.minute)
        .withStatusObserver(observer)

      val running = projection.run()
      try {
        handling.expectMessage(Seq("a1", "a2"))
        tailSeen.expectMessage(Done)
      } finally {
        val stopped = running.stop()
        handlerDone.success(Done)
        stopped.futureValue shouldBe Done
      }

      progressed.expectMessage(OffsetProgress(Envelope(pid, 2, "a2")))
      val reopened = createOffsetStore(projectionId, sourceProvider)
      reopened.readOffset[TimestampOffset]().futureValue.map(_.timestamp) shouldBe Some(start.plusMillis(1))
      reopened.storedSeqNr(pid) shouldBe 2L
      reopened.storedSeqNr(filteredPid) shouldBe 0L
    }

    "verify grouped async recovery does not report progress for already stored envelopes" in {
      val projectionId = genRandomProjectionId()
      val pid = "entity|duplicate"
      val envelope = createEnvelopes(pid, 1).head
      val sourceProvider = createBacktrackingSourceProvider(Vector(envelope))
      createOffsetStore(projectionId, sourceProvider).saveOffset(OffsetPidSeqNr(envelope.offset, pid,
        1L)).futureValue shouldBe Done

      val calls = new AtomicInteger
      val (observer, _, processed, reported) = observeRecovery()
      val projection = R2dbcProjection
        .groupedWithinAsync(
          projectionId,
          Some(settings),
          sourceProvider,
          handler = () =>
            Handler[Seq[EventEnvelope[String]]] { _ =>
              calls.incrementAndGet()
              Future.successful(Done)
            })
        .withGroup(1, 1.minute)
        .withStatusObserver(observer)

      projectionTestKit.runWithTestSink(projection) { sink =>
        sink.request(2).expectNext(Done).expectComplete()
      }
      calls.get() shouldBe 0
      processed.get() shouldBe 0
      reported.get() shouldBe 0
    }

    "verify grouped async recovery does not save a skipped offset after stopping during a retry" in {
      val projectionId = genRandomProjectionId()
      val sourceProvider = createSourceProvider(createEnvelopes("entity|stop", 1), complete = false)
      val retryStarted = createTestProbe[Done]()
      val retryOutcome = Promise[Done]()
      val failure = TestException("failed group")
      val calls = new AtomicInteger
      val projection = R2dbcProjection
        .groupedWithinAsync(
          projectionId,
          Some(settings),
          sourceProvider,
          handler = () =>
            Handler[Seq[EventEnvelope[String]]] { _ =>
              if (calls.incrementAndGet() == 1) Future.failed(failure)
              else {
                retryStarted.ref ! Done
                retryOutcome.future
              }
            })
        .withGroup(1, 1.minute)
        .withRecoveryStrategy(HandlerRecoveryStrategy.retryAndSkip(1, 10.millis))

      val running = projection.run()
      try retryStarted.expectMessage(Done)
      finally {
        val stopped = running.stop()
        retryOutcome.tryFailure(failure)
        stopped.futureValue shouldBe Done
      }
      calls.get() shouldBe 2
      createOffsetStore(projectionId, sourceProvider).readOffset[TimestampOffset]().futureValue shouldBe None
    }

    if (settings.dialect == Dialect.Postgres) {
      List(false, true).foreach { failInHandler =>
        val stage = if (failInHandler) "skip" else "success"
        s"verify grouped async recovery rolls back a failed PostgreSQL checkpoint commit after handler $stage" in {
          val table = "projection_recovery_" + UUID.randomUUID().toString.replace("-", "")
          val txSettings = settings.withTimestampOffsetTable(table).withOffsetBatchSize(1)
          val qualifiedTable = txSettings.timestampOffsetTableWithSchema
          val projectionId = genRandomProjectionId()
          val start = TestClock.nowMicros().instant()
          val envelopes = Vector(
            createEnvelope("entity|a", 1, start, "a1"),
            createEnvelope("entity|b", 1, start.plusMillis(1), "b1"))
          val sourceProvider = createSourceProvider(envelopes)

          // Both inserts can succeed. Only commit checks the additional unique constraint.
          r2dbcExecutor
            .executeDdl("create deferred checkpoint constraint") { conn =>
              conn.createStatement(s"CREATE TABLE $qualifiedTable (LIKE ${settings.timestampOffsetTableWithSchema} " +
                "INCLUDING ALL, UNIQUE (projection_name, seq_nr) DEFERRABLE INITIALLY DEFERRED)")
            }
            .futureValue

          try {
            val handled = createTestProbe[Seq[String]]()
            val calls = new AtomicInteger
            val (observer, _, processed, reported) = observeRecovery()
            val projection = R2dbcProjection
              .groupedWithinAsync(
                projectionId,
                Some(txSettings),
                sourceProvider,
                handler = () =>
                  Handler[Seq[EventEnvelope[String]]] { batch =>
                    calls.incrementAndGet()
                    handled.ref ! batch.map(_.event)
                    if (failInHandler) Future.failed(TestException("failed group"))
                    else Future.successful(Done)
                  })
              .withGroup(envelopes.size, 1.minute)
              .withRecoveryStrategy(HandlerRecoveryStrategy.retryAndSkip(1, 10.millis))
              .withStatusObserver(observer)

            projectionTestKit.runWithTestSink(projection) { sink =>
              val cause = sink.request(1).expectError()
              cause shouldBe a[R2dbcException]
              cause.asInstanceOf[R2dbcException].getSqlState shouldBe "23505"
            }
            val expectedAttempts = if (failInHandler) 2 else 1
            handled.receiveMessages(expectedAttempts).foreach(_ shouldBe Seq("a1", "b1"))
            calls.get() shouldBe expectedAttempts
            processed.get() shouldBe 0
            reported.get() shouldBe 0
            val reopened =
              R2dbcOffsetStore.fromConfig(projectionId, Some(sourceProvider), system, txSettings, r2dbcExecutor)(
                databaseExecutionContext)
            reopened.readOffset[TimestampOffset]().futureValue shouldBe None
          } finally {
            r2dbcExecutor
              .executeDdl("drop deferred checkpoint constraint")(_.createStatement(s"DROP TABLE $qualifiedTable"))
              .futureValue
          }
        }
      }
    }

    "filter duplicates for grouped async projection" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopesWithDuplicates(pid1, pid2)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val result1 = new StringBuffer()
      val result2 = new StringBuffer()

      def handler(): Handler[Seq[EventEnvelope[String]]] = new Handler[Seq[EventEnvelope[String]]] {
        override def process(envelopes: Seq[EventEnvelope[String]]): Future[Done] = {
          Future
            .successful {
              envelopes.foreach { envelope =>
                if (envelope.persistenceId == pid1)
                  result1.append(envelope.event).append("|")
                else
                  result2.append(envelope.event).append("|")
              }
            }
            .map(_ => Done)
        }
      }

      val projection =
        R2dbcProjection.groupedWithinAsync(projectionId, Some(settings), sourceProvider, handler = () => handler())

      projectionTestKit.run(projection) {
        result1.toString shouldBe "e1-1|e1-2|e1-3|e1-4|"
        result2.toString shouldBe "e2-1|e2-2|e2-3|"
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "filter out unknown sequence numbers for grouped async projection" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()

      val startTime = TestClock.nowMicros().instant()
      val sourceProvider = new TestSourceProviderWithInput()
      implicit val offsetStore: R2dbcOffsetStore =
        R2dbcOffsetStore.fromConfig(projectionId, Some(sourceProvider), system, settings, r2dbcExecutor)(
          databaseExecutionContext)

      val result1 = new StringBuffer()
      val result2 = new StringBuffer()

      def handler(): Handler[Seq[EventEnvelope[String]]] = new Handler[Seq[EventEnvelope[String]]] {
        override def process(envelopes: Seq[EventEnvelope[String]]): Future[Done] = {
          Future
            .successful {
              envelopes.foreach { envelope =>
                if (envelope.persistenceId == pid1)
                  result1.append(envelope.event).append("|")
                else
                  result2.append(envelope.event).append("|")
              }
            }
            .map(_ => Done)
        }
      }

      val projectionRef = spawn(
        ProjectionBehavior(
          R2dbcProjection.groupedWithinAsync(projectionId, Some(settings), sourceProvider, handler = () => handler())))
      val input = sourceProvider.input.futureValue

      val envelopes1 = createEnvelopesUnknownSequenceNumbers(startTime, pid1, pid2)
      envelopes1.foreach(input ! _)

      eventually {
        result1.toString shouldBe "e1-1|e1-2|e1-3|"
        result2.toString shouldBe "e2-1|"
      }

      // simulate backtracking
      logger.debug("Starting backtracking")
      val envelopes2 = createEnvelopesBacktrackingUnknownSequenceNumbers(startTime, pid1, pid2)
      envelopes2.foreach(input ! _)

      eventually {
        result1.toString shouldBe "e1-1|e1-2|e1-3|e1-4|e1-5|e1-6|"
        result2.toString shouldBe "e2-1|e2-2|e2-3|e2-4|"
      }

      eventually {
        offsetShouldBe(envelopes2.last.offset)
      }
      projectionRef ! ProjectionBehavior.Stop
    }

    "be able to skip envelopes but still store offset for grouped async projection" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6).map { env =>
        if (env.event == "e3" || env.event == "e4" || env.event == "e6")
          markAsFilteredEvent(env)
        else
          env
      }
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val result = new StringBuffer()

      def handler(): Handler[Seq[EventEnvelope[String]]] =
        new Handler[Seq[EventEnvelope[String]]] {
          override def process(envelopes: Seq[EventEnvelope[String]]): Future[Done] = {
            Future {
              envelopes.foreach(env => result.append(env.event).append("|"))
            }.map(_ => Done)
          }
        }

      val projection =
        R2dbcProjection
          .groupedWithinAsync(projectionId, Some(settings), sourceProvider, handler = () => handler())
          .withGroup(2, 3.seconds)

      offsetShouldBeEmpty()
      projectionTestKit.run(projection) {
        result.toString shouldBe "e1|e2|e5|"
      }

      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }
  }

  "A R2DBC at-least-once projection with TimestampOffset" must {

    "persist projection and offset" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val projection =
        R2dbcProjection.atLeastOnce(projectionId, Some(settings), sourceProvider, handler = () => new ConcatHandler)

      offsetShouldBeEmpty()
      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1|e2|e3|e4|e5|e6")
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "filter duplicates" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopesWithDuplicates(pid1, pid2)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val projection =
        R2dbcProjection.atLeastOnce(projectionId, Some(settings), sourceProvider, handler = () => new ConcatHandler)

      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1-1|e1-2|e1-3|e1-4")(pid1)
        projectedValueShouldBe("e2-1|e2-2|e2-3")(pid2)
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "filter out unknown sequence numbers" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()

      val startTime = TestClock.nowMicros().instant()
      val sourceProvider = new TestSourceProviderWithInput()
      implicit val offsetStore: R2dbcOffsetStore =
        R2dbcOffsetStore.fromConfig(projectionId, Some(sourceProvider), system, settings, r2dbcExecutor)(
          databaseExecutionContext)

      val projectionRef = spawn(
        ProjectionBehavior(
          R2dbcProjection.atLeastOnce(projectionId, Some(settings), sourceProvider, handler = () => new ConcatHandler)))
      val input = sourceProvider.input.futureValue

      val envelopes1 = createEnvelopesUnknownSequenceNumbers(startTime, pid1, pid2)
      envelopes1.foreach(input ! _)

      eventually {
        projectedValueShouldBe("e1-1|e1-2|e1-3")(pid1)
        projectedValueShouldBe("e2-1")(pid2)
      }

      // simulate backtracking
      logger.debug("Starting backtracking")
      val envelopes2 = createEnvelopesBacktrackingUnknownSequenceNumbers(startTime, pid1, pid2)
      envelopes2.foreach(input ! _)

      eventually {
        projectedValueShouldBe("e1-1|e1-2|e1-3|e1-4|e1-5|e1-6")(pid1)
        projectedValueShouldBe("e2-1|e2-2|e2-3|e2-4")(pid2)
      }

      eventually {
        offsetShouldBe(envelopes2.last.offset)
      }
      projectionRef ! ProjectionBehavior.Stop
    }

    "re-delivery inflight events after failure with retry recovery strategy" in {
      implicit val pid1 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid1, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val failOnce = new AtomicBoolean(true)
      val failPredicate = (ev: EventEnvelope[String]) => {
        // fail on first call for event 4, let it pass afterwards
        ev.sequenceNr == 4 && failOnce.compareAndSet(true, false)
      }
      val bogusEventHandler = new ConcatHandler(failPredicate)

      val projectionFailing =
        R2dbcProjection
          .atLeastOnce(projectionId, Some(settings), sourceProvider, handler = () => bogusEventHandler)
          .withSaveOffset(afterEnvelopes = 5, afterDuration = 2.seconds)
          .withRecoveryStrategy(HandlerRecoveryStrategy.retryAndSkip(2, 10.millis))

      offsetShouldBeEmpty()
      projectionTestKit.run(projectionFailing) {
        projectedValueShouldBe("e1|e2|e3|e4|e5|e6")
      }

      bogusEventHandler.attempts shouldBe 1

      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "be able to skip envelopes but still store offset" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6).map { env =>
        if (env.event == "e3" || env.event == "e4" || env.event == "e6")
          markAsFilteredEvent(env)
        else
          env
      }
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val projection =
        R2dbcProjection.atLeastOnce(projectionId, Some(settings), sourceProvider, handler = () => new ConcatHandler)

      offsetShouldBeEmpty()
      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1|e2|e5")
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "handle async projection" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val result = new StringBuffer()

      def handler(): Handler[EventEnvelope[String]] = new Handler[EventEnvelope[String]] {
        override def process(envelope: EventEnvelope[String]): Future[Done] = {
          Future
            .successful {
              result.append(envelope.event).append("|")
            }
            .map(_ => Done)
        }
      }

      val projection =
        R2dbcProjection.atLeastOnceAsync(projectionId, Some(settings), sourceProvider, handler = () => handler())

      projectionTestKit.run(projection) {
        result.toString shouldBe "e1|e2|e3|e4|e5|e6|"
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "re-delivery inflight events after failure with retry recovery strategy for async projection" in {
      implicit val pid1 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid1, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val failOnce = new AtomicBoolean(true)
      val failPredicate = (ev: EventEnvelope[String]) => {
        // fail on first call for event 4, let it pass afterwards
        ev.sequenceNr == 4 && failOnce.compareAndSet(true, false)
      }

      val result = new StringBuffer()
      def handler(): Handler[EventEnvelope[String]] = new Handler[EventEnvelope[String]] {
        override def process(envelope: EventEnvelope[String]): Future[Done] = {
          if (failPredicate(envelope)) {
            throw TestException(s"failed to process event '${envelope.sequenceNr}'")
          } else {
            Future
              .successful {
                result.append(envelope.event).append("|")
              }
              .map(_ => Done)
          }
        }
      }

      val projectionFailing =
        R2dbcProjection
          .atLeastOnceAsync(projectionId, Some(settings), sourceProvider, handler = () => handler())
          .withSaveOffset(afterEnvelopes = 5, afterDuration = 2.seconds)
          .withRecoveryStrategy(HandlerRecoveryStrategy.retryAndSkip(2, 10.millis))

      offsetShouldBeEmpty()
      projectionTestKit.run(projectionFailing) {
        result.toString shouldBe "e1|e2|e3|e4|e5|e6|"
      }

      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    List(false, true).foreach { async =>
      val name = if (async) "async projection" else "projection"

      def atLeastOnce(projectionId: ProjectionId, sourceProvider: TestTimestampSourceProvider)(
          process: EventEnvelope[String] => Future[Done]) =
        if (async)
          R2dbcProjection.atLeastOnceAsync(
            projectionId,
            Some(settings),
            sourceProvider,
            handler = () => Handler[EventEnvelope[String]](process))
        else
          R2dbcProjection.atLeastOnce(
            projectionId,
            Some(settings),
            sourceProvider,
            handler = () => R2dbcHandler[EventEnvelope[String]]((_, envelope) => process(envelope)))

      List(
        ("skip", HandlerRecoveryStrategy.skip, 1),
        ("retryAndSkip", HandlerRecoveryStrategy.retryAndSkip(1, 10.millis), 2)).foreach {
        case (strategyName, strategy, saveAfter) =>
          s"store offset of failing events and continue with $strategyName for $name, save after $saveAfter" in {
            val pid = UUID.randomUUID().toString
            val projectionId = genRandomProjectionId()
            val envelopes = createEnvelopes(pid, 5)
            val sourceProvider = createSourceProvider(envelopes)
            val handled = new StringBuffer()

            val projection = atLeastOnce(projectionId, sourceProvider) { envelope =>
              if (envelope.sequenceNr == 2 || envelope.sequenceNr == 5)
                Future.failed(TestException(s"failed to process event '${envelope.sequenceNr}'"))
              else {
                handled.append(envelope.event).append("|")
                Future.successful(Done)
              }
            }.withSaveOffset(saveAfter, 100.millis).withRecoveryStrategy(strategy)

            projectionTestKit.run(projection) {
              handled.toString shouldBe "e1|e3|e4|"
              val reopened = createOffsetStore(projectionId, sourceProvider)
              reopened.readOffset[TimestampOffset]().futureValue.map(_.timestamp) shouldBe Some(
                envelopes.last.offset.asInstanceOf[TimestampOffset].timestamp)
              reopened.storedSeqNr(pid) shouldBe 5L
            }
          }
      }

      s"not store offset of a rejected envelope when using RecoveryStrategy.skip for $name" in {
        val pid = UUID.randomUUID().toString
        val projectionId = genRandomProjectionId()
        val envelopes = createEnvelopes(pid, 3)
        // seqNr 3 is first rejected because seqNr 2 is missing, and there is no replay support
        val input = Vector(envelopes(0), backtrackingEnvelope(envelopes(2)), envelopes(1), envelopes(2))
        val sourceProvider = createBacktrackingSourceProvider(input)
        val handled = new StringBuffer()

        val projection = atLeastOnce(projectionId, sourceProvider) { envelope =>
          if (envelope.sequenceNr == 1) Future.failed(TestException("failed to process event"))
          else {
            handled.append(envelope.event).append("|")
            Future.successful(Done)
          }
        }.withSaveOffset(1, 1.minute).withRecoveryStrategy(HandlerRecoveryStrategy.skip)

        projectionTestKit.run(projection) {
          handled.toString shouldBe "e2|e3|"
        }
      }

      s"not store offset of an envelope that could not be loaded when using RecoveryStrategy.skip for $name" in {
        val pid = UUID.randomUUID().toString
        val projectionId = genRandomProjectionId()
        val envelope = createEnvelopes(pid, 1).head
        val source = TestSourceProvider[TimestampOffset, EventEnvelope[String]](
          Source.single(backtrackingEnvelope(envelope)),
          _.offset.asInstanceOf[TimestampOffset]).withAllowCompletion(true)
        // no envelopes to load from
        val sourceProvider = new TestTimestampSourceProvider(Vector.empty, source, persistenceExt.numberOfSlices - 1)
        val calls = new AtomicInteger

        val projection = atLeastOnce(projectionId, sourceProvider) { _ =>
          calls.incrementAndGet()
          Future.successful(Done)
        }.withSaveOffset(1, 1.minute).withRecoveryStrategy(HandlerRecoveryStrategy.skip)

        projectionTestKit.runWithTestSink(projection) { sink =>
          sink.request(2).expectNext(Done).expectComplete()
        }
        calls.get() shouldBe 0
        createOffsetStore(projectionId, sourceProvider).readOffset[TimestampOffset]().futureValue shouldBe None
      }

      s"not store a skipped offset after stopping during a retry for $name" in {
        val projectionId = genRandomProjectionId()
        val sourceProvider = createSourceProvider(createEnvelopes(UUID.randomUUID().toString, 1), complete = false)
        val retryStarted = createTestProbe[Done]()
        val retryOutcome = Promise[Done]()
        val failure = TestException("failed event")
        val calls = new AtomicInteger

        val projection = atLeastOnce(projectionId, sourceProvider) { _ =>
          if (calls.incrementAndGet() == 1) Future.failed(failure)
          else {
            retryStarted.ref ! Done
            retryOutcome.future
          }
        }.withSaveOffset(1, 1.minute).withRecoveryStrategy(HandlerRecoveryStrategy.retryAndSkip(1, 10.millis))

        val running = projection.run()
        try retryStarted.expectMessage(Done)
        finally {
          val stopped = running.stop()
          retryOutcome.tryFailure(failure)
          stopped.futureValue shouldBe Done
        }
        calls.get() shouldBe 2
        createOffsetStore(projectionId, sourceProvider).readOffset[TimestampOffset]().futureValue shouldBe None
      }
    }

    "filter duplicates for async projection" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopesWithDuplicates(pid1, pid2)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val result1 = new StringBuffer()
      val result2 = new StringBuffer()

      def handler(): Handler[EventEnvelope[String]] = new Handler[EventEnvelope[String]] {
        override def process(envelope: EventEnvelope[String]): Future[Done] = {
          Future
            .successful {
              if (envelope.persistenceId == pid1)
                result1.append(envelope.event).append("|")
              else
                result2.append(envelope.event).append("|")
            }
            .map(_ => Done)
        }
      }

      val projection =
        R2dbcProjection.atLeastOnceAsync(projectionId, Some(settings), sourceProvider, handler = () => handler())

      projectionTestKit.run(projection) {
        result1.toString shouldBe "e1-1|e1-2|e1-3|e1-4|"
        result2.toString shouldBe "e2-1|e2-2|e2-3|"
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "filter out unknown sequence numbers for async projection" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val startTime = TestClock.nowMicros().instant()
      val sourceProvider = new TestSourceProviderWithInput()
      implicit val offsetStore: R2dbcOffsetStore =
        R2dbcOffsetStore.fromConfig(projectionId, Some(sourceProvider), system, settings, r2dbcExecutor)(
          databaseExecutionContext)

      val result1 = new StringBuffer()
      val result2 = new StringBuffer()

      def handler(): Handler[EventEnvelope[String]] = new Handler[EventEnvelope[String]] {
        override def process(envelope: EventEnvelope[String]): Future[Done] = {
          Future
            .successful {
              if (envelope.persistenceId == pid1)
                result1.append(envelope.event).append("|")
              else
                result2.append(envelope.event).append("|")
            }
            .map(_ => Done)
        }
      }

      val projectionRef = spawn(
        ProjectionBehavior(
          R2dbcProjection.atLeastOnceAsync(projectionId, Some(settings), sourceProvider, handler = () => handler())))
      val input = sourceProvider.input.futureValue

      val envelopes1 = createEnvelopesUnknownSequenceNumbers(startTime, pid1, pid2)
      envelopes1.foreach(input ! _)

      eventually {
        result1.toString shouldBe "e1-1|e1-2|e1-3|"
        result2.toString shouldBe "e2-1|"
      }

      // simulate backtracking
      logger.debug("Starting backtracking")
      val envelopes2 = createEnvelopesBacktrackingUnknownSequenceNumbers(startTime, pid1, pid2)
      envelopes2.foreach(input ! _)

      eventually {
        result1.toString shouldBe "e1-1|e1-2|e1-3|e1-4|e1-5|e1-6|"
        result2.toString shouldBe "e2-1|e2-2|e2-3|e2-4|"
      }

      eventually {
        offsetShouldBe(envelopes2.last.offset)
      }
      projectionRef ! ProjectionBehavior.Stop
    }

    "be able to skip envelopes but still store offset for async projection" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()

      val envelopes = createEnvelopes(pid, 6).map { env =>
        if (env.event == "e3" || env.event == "e4" || env.event == "e6")
          markAsFilteredEvent(env)
        else
          env
      }

      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val projection =
        R2dbcProjection.atLeastOnce(projectionId, Some(settings), sourceProvider, handler = () => new ConcatHandler)

      offsetShouldBeEmpty()
      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1|e2|e5")
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }
  }

  "A R2DBC flow projection with TimestampOffset" must {

    "persist projection and offset" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      offsetShouldBeEmpty()

      val flowHandler =
        FlowWithContext[EventEnvelope[String], ProjectionContext]
          .mapAsync(1) { env =>
            withRepo(_.concatToText(env.persistenceId, env.event))
          }

      val projection =
        R2dbcProjection
          .atLeastOnceFlow(projectionId, Some(settings), sourceProvider, handler = flowHandler)
          .withSaveOffset(1, 1.minute)

      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1|e2|e3|e4|e5|e6")
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "filter duplicates" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopesWithDuplicates(pid1, pid2)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      info(s"pid1 [$pid1], pid2 [$pid2]")

      val flowHandler =
        FlowWithContext[EventEnvelope[String], ProjectionContext]
          .mapAsync(1) { env =>
            withRepo(_.concatToText(env.persistenceId, env.event))
          }

      val projection =
        R2dbcProjection
          .atLeastOnceFlow(projectionId, Some(settings), sourceProvider, handler = flowHandler)
          .withSaveOffset(2, 1.minute)

      projectionTestKit.run(projection) {
        projectedValueShouldBe("e1-1|e1-2|e1-3|e1-4")(pid1)
        projectedValueShouldBe("e2-1|e2-2|e2-3")(pid2)
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }

    "filter out unknown sequence numbers" in {
      val pid1 = UUID.randomUUID().toString
      val pid2 = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()

      val startTime = TestClock.nowMicros().instant()
      val sourceProvider = new TestSourceProviderWithInput()
      implicit val offsetStore: R2dbcOffsetStore =
        R2dbcOffsetStore.fromConfig(projectionId, Some(sourceProvider), system, settings, r2dbcExecutor)(
          databaseExecutionContext)

      val flowHandler =
        FlowWithContext[EventEnvelope[String], ProjectionContext]
          .mapAsync(1) { env =>
            withRepo(_.concatToText(env.persistenceId, env.event))
          }

      val projectionRef = spawn(
        ProjectionBehavior(
          R2dbcProjection
            .atLeastOnceFlow(projectionId, Some(settings), sourceProvider, handler = flowHandler)
            .withSaveOffset(2, 1.minute)))
      val input = sourceProvider.input.futureValue

      val envelopes1 = createEnvelopesUnknownSequenceNumbers(startTime, pid1, pid2)
      envelopes1.foreach(input ! _)

      eventually {
        projectedValueShouldBe("e1-1|e1-2|e1-3")(pid1)
        projectedValueShouldBe("e2-1")(pid2)
      }

      // simulate backtracking
      logger.debug("Starting backtracking")
      val envelopes2 = createEnvelopesBacktrackingUnknownSequenceNumbers(startTime, pid1, pid2)
      envelopes2.foreach(input ! _)

      eventually {
        projectedValueShouldBe("e1-1|e1-2|e1-3|e1-4|e1-5|e1-6")(pid1)
        projectedValueShouldBe("e2-1|e2-2|e2-3|e2-4")(pid2)
      }

      eventually {
        offsetShouldBe(envelopes2.last.offset)
      }
      projectionRef ! ProjectionBehavior.Stop
    }

    "not support skipping envelopes but still store offset" in {
      // This is a limitation for atLeastOnceFlow and this test is just
      // capturing current behavior of not supporting the feature of skipping
      // envelopes that are marked with NotUsed in the eventMetadata.
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6).map { env =>
        if (env.event == "e3" || env.event == "e4" || env.event == "e6")
          markAsFilteredEvent(env)
        else
          env
      }
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      offsetShouldBeEmpty()

      val flowHandler =
        FlowWithContext[EventEnvelope[String], ProjectionContext]
          .mapAsync(1) { env =>
            withRepo(_.concatToText(env.persistenceId, env.event))
          }

      val projection =
        R2dbcProjection
          .atLeastOnceFlow(projectionId, Some(settings), sourceProvider, handler = flowHandler)
          .withSaveOffset(1, 1.minute)

      projectionTestKit.run(projection) {
        // e3, e4, e6 are still included
        projectedValueShouldBe("e1|e2|e3|e4|e5|e6")
      }
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
    }
  }

  "R2dbcProjection management with TimestampOffset" must {

    "restart from beginning when offset is cleared" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val projection =
        R2dbcProjection
          .exactlyOnce(
            projectionId,
            Some(settings),
            sourceProvider,
            handler = () =>
              R2dbcHandler[EventEnvelope[String]] { (session, envelope) =>
                TestRepository(session, settings).concatToText(envelope.persistenceId, envelope.event)
              })

      offsetShouldBeEmpty()

      // not using ProjectionTestKit because want to test ProjectionManagement
      spawn(ProjectionBehavior(projection))
      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
      ProjectionManagement(system).getOffset(projectionId).futureValue shouldBe Some(envelopes.last.offset)
      projectedValueShouldBe("e1|e2|e3|e4|e5|e6")

      ProjectionManagement(system).clearOffset(projectionId).futureValue shouldBe Done
      eventually {
        projectedValueShouldBe("e1|e2|e3|e4|e5|e6|e1|e2|e3|e4|e5|e6")
      }
    }

    "restart from updated offset" in {
      implicit val pid = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes)
      implicit val offsetStore: R2dbcOffsetStore = createOffsetStore(projectionId, sourceProvider)

      val projection =
        R2dbcProjection
          .exactlyOnce(
            projectionId,
            Some(settings),
            sourceProvider,
            handler = () =>
              R2dbcHandler[EventEnvelope[String]] { (session, envelope) =>
                TestRepository(session, settings).concatToText(envelope.persistenceId, envelope.event)
              })

      offsetShouldBeEmpty()

      // not using ProjectionTestKit because want to test ProjectionManagement
      spawn(ProjectionBehavior(projection))

      eventually {
        offsetShouldBe(envelopes.last.offset)
      }
      ProjectionManagement(system).getOffset(projectionId).futureValue shouldBe Some(envelopes.last.offset)
      projectedValueShouldBe("e1|e2|e3|e4|e5|e6")

      ProjectionManagement(system).updateOffset(projectionId, envelopes(2).offset).futureValue shouldBe Done
      eventually {
        projectedValueShouldBe("e1|e2|e3|e4|e5|e6|e4|e5|e6")
      }
    }

  }

  "R2dbcProjection delete of old offsets with TimestampOffset" must {

    val deleteInterval = 100.millis

    // counts the scheduled deletes of old offsets
    def createSpyOffsetStore(
        projectionId: ProjectionId,
        sourceProvider: TestTimestampSourceProvider,
        deleteCount: AtomicInteger): R2dbcOffsetStore = {
      val spySettings = settings.withDeleteInterval(JDuration.ofMillis(deleteInterval.toMillis))
      // same dialect selection as R2dbcOffsetStore.fromConfig
      settings.dialect match {
        case Dialect.Postgres | Dialect.Yugabyte =>
          new R2dbcOffsetStore(projectionId, Some(sourceProvider), system, spySettings, r2dbcExecutor)(
            databaseExecutionContext) {
            override def deleteOldTimestampOffsets(): Future[Long] = {
              deleteCount.incrementAndGet()
              super.deleteOldTimestampOffsets()
            }
          }
        case Dialect.MySQL =>
          new MySQLR2dbcOffsetStore(projectionId, Some(sourceProvider), system, spySettings, r2dbcExecutor)(
            databaseExecutionContext) {
            override def deleteOldTimestampOffsets(): Future[Long] = {
              deleteCount.incrementAndGet()
              super.deleteOldTimestampOffsets()
            }
          }
        case Dialect.MariaDB =>
          new MariaDBR2dbcOffsetStore(projectionId, Some(sourceProvider), system, spySettings, r2dbcExecutor)(
            databaseExecutionContext) {
            override def deleteOldTimestampOffsets(): Future[Long] = {
              deleteCount.incrementAndGet()
              super.deleteOldTimestampOffsets()
            }
          }
        case Dialect.H2 =>
          new H2R2dbcOffsetStore(projectionId, Some(sourceProvider), system, spySettings, r2dbcExecutor)(
            databaseExecutionContext) {
            override def deleteOldTimestampOffsets(): Future[Long] = {
              deleteCount.incrementAndGet()
              super.deleteOldTimestampOffsets()
            }
          }
        case other => throw new IllegalArgumentException(s"Unsupported dialect [$other]")
      }
    }

    def createProjection(
        projectionId: ProjectionId,
        sourceProvider: TestTimestampSourceProvider,
        offsetStore: R2dbcOffsetStore,
        handler: () => Handler[EventEnvelope[String]]): R2dbcProjectionImpl[TimestampOffset, EventEnvelope[String]] = {
      // same as R2dbcProjection.atLeastOnceAsync, but with the spy offset store
      val adaptedHandler =
        R2dbcProjectionImpl.adaptedHandlerForAtLeastOnceAsync(sourceProvider, handler, offsetStore)(
          system.executionContext,
          system)
      new R2dbcProjectionImpl(
        projectionId,
        settings,
        settingsOpt = None,
        sourceProvider,
        restartBackoffOpt = None,
        offsetStrategy = AtLeastOnce(),
        handlerStrategy = SingleHandlerStrategy(adaptedHandler),
        NoopStatusObserver,
        offsetStore)
    }

    def deleteCountShouldNotChange(deleteCount: AtomicInteger): Unit = {
      // let a delete that was already due when the task was cancelled complete
      Thread.sleep((deleteInterval * 2).toMillis)
      val count = deleteCount.get()
      Thread.sleep((deleteInterval * 10).toMillis)
      deleteCount.get() shouldBe count
    }

    "only run the periodic delete while the projection is running" in {
      implicit val pid: String = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes, complete = false)
      val deleteCount = new AtomicInteger()
      val offsetStore = createSpyOffsetStore(projectionId, sourceProvider, deleteCount)
      val handler: () => Handler[EventEnvelope[String]] = () =>
        new Handler[EventEnvelope[String]] {
          override def process(envelope: EventEnvelope[String]): Future[Done] = Future.successful(Done)
        }
      val projection = createProjection(projectionId, sourceProvider, offsetStore, handler)

      // nothing is scheduled when the projection is created
      Thread.sleep((deleteInterval * 5).toMillis)
      deleteCount.get() shouldBe 0

      val projectionRef = spawn(ProjectionBehavior(projection))
      eventually {
        deleteCount.get() should be >= 2
      }

      // the management command stops the running projection and starts it again,
      // the delete task of the new run must not be cancelled by the completion of the previous run
      ProjectionManagement(system).updateOffset(projectionId, envelopes(2).offset).futureValue shouldBe Done
      val countAfterRestart = deleteCount.get()
      eventually {
        deleteCount.get() should be >= countAfterRestart + 3
      }

      projectionRef ! ProjectionBehavior.Stop
      createTestProbe().expectTerminated(projectionRef)
      deleteCountShouldNotChange(deleteCount)
    }

    "stop the periodic delete when the projection gives up after max restarts" in {
      implicit val pid: String = UUID.randomUUID().toString
      val projectionId = genRandomProjectionId()
      val envelopes = createEnvelopes(pid, 6)
      val sourceProvider = createSourceProvider(envelopes, complete = false)
      val deleteCount = new AtomicInteger()
      val offsetStore = createSpyOffsetStore(projectionId, sourceProvider, deleteCount)
      val handlerProbe = createTestProbe[String]()
      val failingHandler: () => Handler[EventEnvelope[String]] = () =>
        new Handler[EventEnvelope[String]] {
          override def process(envelope: EventEnvelope[String]): Future[Done] = {
            handlerProbe.ref ! envelope.event
            Future.failed(TestException("always failing"))
          }
        }
      val projection =
        createProjection(projectionId, sourceProvider, offsetStore, failingHandler)
          .withRestartBackoff(deleteInterval * 3, deleteInterval * 3, 0.0, maxRestarts = 1)

      val projectionRef = spawn(ProjectionBehavior(projection))
      // first run and one restart, after which the stream gives up and completes
      handlerProbe.expectMessage("e1")
      handlerProbe.expectMessage("e1")
      handlerProbe.expectNoMessage(deleteInterval * 5)

      // the actor is still alive, but the task of the completed stream must not keep running
      deleteCountShouldNotChange(deleteCount)

      projectionRef ! ProjectionBehavior.Stop
    }
  }
}
