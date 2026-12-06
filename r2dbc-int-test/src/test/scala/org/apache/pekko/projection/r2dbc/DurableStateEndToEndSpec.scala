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
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Behavior
import pekko.actor.typed.scaladsl.Behaviors
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.persistence.query.DurableStateChange
import pekko.persistence.query.Offset
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.UpdatedDurableState
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.StateSettings
import pekko.persistence.r2dbc.state.javadsl.{ R2dbcDurableStateStore => JavaR2dbcDurableStateStore }
import pekko.persistence.r2dbc.state.scaladsl.R2dbcDurableStateStore
import pekko.persistence.state.DurableStateStoreRegistry
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.state.scaladsl.DurableStateBehavior
import pekko.projection.HandlerRecoveryStrategy
import pekko.projection.ProjectionBehavior
import pekko.projection.ProjectionId
import pekko.projection.StatusObserver
import pekko.projection.TestStatusObserver
import pekko.projection.internal.NoopStatusObserver
import pekko.projection.r2dbc.scaladsl.R2dbcHandler
import pekko.projection.r2dbc.scaladsl.R2dbcProjection
import pekko.projection.r2dbc.scaladsl.R2dbcSession
import pekko.projection.state.javadsl.{ DurableStateSourceProvider => JavaDurableStateSourceProvider }
import pekko.projection.state.scaladsl.DurableStateSourceProvider
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.scalatest.wordspec.AnyWordSpecLike
import org.slf4j.LoggerFactory

object DurableStateEndToEndSpec {

  val config: Config = ConfigFactory
    .parseString("""
    pekko.persistence.r2dbc {
      query {
        refresh-interval = 1s
        # stress more by using a small buffer (sql limit)
        buffer-size = 10
      }
    }
    """)
    .withFallback(TestConfig.config)

  object DurableStatePersister {
    import pekko.persistence.typed.state.scaladsl.Effect

    sealed trait Command
    final case class Persist(payload: Any) extends Command
    final case class PersistWithAck(payload: Any, replyTo: ActorRef[Done]) extends Command
    final case class Ping(replyTo: ActorRef[Done]) extends Command
    final case class Stop(replyTo: ActorRef[Done]) extends Command

    def apply(pid: String): Behavior[Command] =
      apply(PersistenceId.ofUniqueId(pid))

    def apply(pid: PersistenceId): Behavior[Command] = {
      Behaviors.setup { context =>
        DurableStateBehavior[Command, Any](persistenceId = pid, "",
          {
            (_, command) =>
              command match {
                case command: Persist =>
                  context.log.debugN(
                    "Persist [{}], pid [{}], seqNr [{}]",
                    command.payload,
                    pid.id,
                    DurableStateBehavior.lastSequenceNumber(context) + 1)
                  Effect.persist(command.payload)
                case command: PersistWithAck =>
                  context.log.debugN(
                    "Persist [{}], pid [{}], seqNr [{}]",
                    command.payload,
                    pid.id,
                    DurableStateBehavior.lastSequenceNumber(context) + 1)
                  Effect.persist(command.payload).thenRun(_ => command.replyTo ! Done)
                case Ping(replyTo) =>
                  replyTo ! Done
                  Effect.none
                case Stop(replyTo) =>
                  replyTo ! Done
                  Effect.stop()
              }
          })
      }
    }
  }

  class TestHandler(val projectionId: ProjectionId, val sliceRange: Range)
      extends R2dbcHandler[DurableStateChange[String]] {
    private val log = LoggerFactory.getLogger(getClass)

    var processed = Vector.empty[DurableStateChange[String]]

    override def process(session: R2dbcSession, envelope: DurableStateChange[String]): Future[Done] = {
      envelope match {
        case upd: UpdatedDurableState[String] =>
          log.debugN("{} Processed {} revision {}", projectionId.key, upd.value, upd.revision)
        case _ =>
      }
      processed :+= envelope
      Future.successful(Done)
    }
  }

}

class DurableStateEndToEndSpec
    extends ScalaTestWithActorTestKit(DurableStateEndToEndSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {
  import DurableStateEndToEndSpec._

  override def typedSystem: ActorSystem[?] = system

  private val settings = R2dbcProjectionSettings(testKit.system)

  override protected def beforeAll(): Unit = {
    super.beforeAll()
  }

  private def createHandlers(projectionName: String, nrOfProjections: Int): Map[ProjectionId, TestHandler] = {
    val sliceRanges =
      DurableStateSourceProvider.sliceRanges(system, R2dbcDurableStateStore.Identifier, nrOfProjections)
    sliceRanges.map { range =>
      val projectionId = ProjectionId(projectionName, s"${range.min}-${range.max}")
      projectionId -> new TestHandler(projectionId, range)
    }.toMap
  }

  private def startProjections(
      entityType: String,
      projectionName: String,
      nrOfProjections: Int,
      handlers: Map[ProjectionId, TestHandler]): Vector[ActorRef[ProjectionBehavior.Command]] = {
    val sliceRanges =
      DurableStateSourceProvider.sliceRanges(system, R2dbcDurableStateStore.Identifier, nrOfProjections)

    sliceRanges.map { range =>
      val projectionId = ProjectionId(projectionName, s"${range.min}-${range.max}")
      val sourceProvider =
        DurableStateSourceProvider
          .changesBySlices[String](system, R2dbcDurableStateStore.Identifier, entityType, range.min, range.max)
      val projection = R2dbcProjection
        .exactlyOnce(
          projectionId,
          Some(settings),
          sourceProvider = sourceProvider,
          handler = () => handlers(projectionId))
      spawn(ProjectionBehavior(projection))
    }.toVector
  }

  "A R2DBC projection with changesBySlices source" must {

    "load a payloadless backtracking update through the Java projection API" in {
      if (settings.dialect != Dialect.Postgres)
        cancel("This fixture sets a PostgreSQL durable state timestamp.")

      val entityType = nextEntityType()
      val seedPid = nextPid(entityType)
      val latePid = nextPid(entityType)
      val projectionId = genRandomProjectionId()
      val stateSettings = new StateSettings(system.settings.config.getConfig("pekko.persistence.r2dbc.state"))
      val stateTable = stateSettings.getDurableStateTableWithSchema(entityType)
      val offsetTable = settings.timestampOffsetTableWithSchema
      val store = DurableStateStoreRegistry(system).getDurableStateStoreFor(
        classOf[JavaR2dbcDurableStateStore[String]],
        JavaR2dbcDurableStateStore.Identifier)
      val handled = createTestProbe[(String, Long, String)]()

      def stateTimestamp(pid: String): Instant =
        r2dbcExecutor.selectOne("durable state timestamp")(
          _.createStatement(s"SELECT db_timestamp FROM $stateTable WHERE persistence_id = $$1").bind(0, pid),
          _.get("db_timestamp", classOf[Instant])).futureValue.get

      def checkpoint(pid: String): Option[(Long, Instant)] =
        r2dbcExecutor.selectOne("durable state projection checkpoint")(
          _.createStatement(
            s"""SELECT seq_nr, timestamp_offset FROM $offsetTable
               |WHERE projection_name = $$1 AND projection_key = $$2 AND persistence_id = $$3""".stripMargin)
            .bind(0, projectionId.name)
            .bind(1, projectionId.key)
            .bind(2, pid),
          row =>
            row.get("seq_nr", classOf[java.lang.Long]).longValue() ->
            row.get("timestamp_offset", classOf[Instant])).futureValue

      def start(observer: StatusObserver[DurableStateChange[String]]) = {
        val sourceProvider = JavaDurableStateSourceProvider.changesBySlices[String](
          system,
          JavaR2dbcDurableStateStore.Identifier,
          entityType,
          0,
          1023)
        val shortBackoff = java.time.Duration.ofMillis(20)
        javadsl.R2dbcProjection.exactlyOnce[Offset, DurableStateChange[String]](
          projectionId,
          Optional.of(settings),
          sourceProvider,
          () =>
            new javadsl.R2dbcHandler[DurableStateChange[String]] {
              override def process(
                  session: javadsl.R2dbcSession,
                  envelope: DurableStateChange[String]): CompletionStage[Done] = envelope match {
                case update: UpdatedDurableState[String] =>
                  handled.ref ! ((update.persistenceId, update.revision, update.value))
                  CompletableFuture.completedFuture(Done)
                case unexpected =>
                  CompletableFuture.failedFuture(new IllegalStateException(s"Unexpected state change: $unexpected"))
              }
            },
          system)
          .withRecoveryStrategy(HandlerRecoveryStrategy.fail)
          .withRestartBackoff(shortBackoff, shortBackoff, 0.0, 0)
          .withStatusObserver(observer)
          .run()
      }

      store.upsertObject(seedPid, 1L, "seed", "").asScala.futureValue shouldBe Done
      val seedTimestamp = stateTimestamp(seedPid)
      val seed = start(NoopStatusObserver)
      try {
        handled.receiveMessage(15.seconds) shouldBe ((seedPid, 1L, "seed"))
        eventually {
          checkpoint(seedPid) shouldBe Some((1L, seedTimestamp))
        }
      } finally {
        val _ = Await.ready(seed.stop(), 15.seconds)
      }

      // Introduce a row that became visible after the checkpoint despite having an earlier database timestamp.
      // Its state data is written by the production Java store, and no projection is running during this setup.
      val lateBy = stateSettings.backtrackingBehindCurrentTime + 1.second
      stateSettings.backtrackingEnabled shouldBe true
      lateBy should be < (stateSettings.backtrackingWindow + stateSettings.backtrackingBehindCurrentTime)
      lateBy.toMillis should be < settings.timeWindow.toMillis
      val lateTimestamp = seedTimestamp.minusMillis(lateBy.toMillis)
      store.upsertObject(latePid, 1L, "late state", "").asScala.futureValue shouldBe Done
      r2dbcExecutor.updateOne("set late durable state timestamp")(
        _.createStatement(s"UPDATE $stateTable SET db_timestamp = $$1 WHERE persistence_id = $$2")
          .bind(0, lateTimestamp)
          .bind(1, latePid)).futureValue shouldBe 1L
      stateTimestamp(latePid) shouldBe lateTimestamp
      checkpoint(latePid) shouldBe None

      val input = Promise[UpdatedDurableState[String]]()
      val committed = Promise[Done]()
      val status = createTestProbe[TestStatusObserver.Status]()
      val observer = new TestStatusObserver[DurableStateChange[String]](status.ref) {
        override def beforeProcess(id: ProjectionId, envelope: DurableStateChange[String]): Unit = envelope match {
          case update: UpdatedDurableState[String] if update.persistenceId == latePid =>
            val _ = input.trySuccess(update)
          case _ =>
        }

        override def offsetProgress(id: ProjectionId, envelope: DurableStateChange[String]): Unit =
          if (envelope.persistenceId == latePid) {
            val _ = committed.trySuccess(Done)
          }

        override def failed(id: ProjectionId, cause: Throwable): Unit = {
          val _ = committed.tryFailure(cause)
        }
      }

      val resumed = start(observer)
      try {
        val backtracked = input.future.futureValue
        backtracked.value shouldBe null
        backtracked.revision shouldBe 1L
        backtracked.offset.asInstanceOf[TimestampOffset].timestamp shouldBe lateTimestamp
        committed.future.futureValue shouldBe Done
        handled.receiveMessage() shouldBe ((latePid, 1L, "late state"))
        checkpoint(latePid) shouldBe Some((1L, lateTimestamp))
      } finally {
        val _ = Await.ready(resumed.stop(), 15.seconds)
      }
    }

    "handle latest updated state exactlyOnce" in {
      val numberOfEntities = 20
      val numberOfChanges = 10 * numberOfEntities
      val entityType = nextEntityType()

      val entities = (0 until numberOfEntities).map { n =>
        val persistenceId = PersistenceId(entityType, s"p$n")
        spawn(DurableStatePersister(persistenceId), s"p$n")
      }

      var revisionPerEntity = Map.empty[Int, Int]

      // write some before starting the projections
      (1 to 50).foreach { n =>
        val p = n % numberOfEntities
        val revision = revisionPerEntity.getOrElse(p, 0) + 1
        revisionPerEntity = revisionPerEntity.updated(p, revision)
        entities(p) ! DurableStatePersister.Persist(s"s$p-$revision")
      }

      val projectionName = UUID.randomUUID().toString
      val handlers = createHandlers(projectionName, nrOfProjections = 4)
      val projections = startProjections(entityType, projectionName, nrOfProjections = 4, handlers)

      // give them some time to start before writing more events
      Thread.sleep(500)

      var n = 51
      while (n <= numberOfChanges) {
        val p = n % numberOfEntities
        val revision = revisionPerEntity.getOrElse(p, 0) + 1
        revisionPerEntity = revisionPerEntity.updated(p, revision)
        entities(p) ! DurableStatePersister.Persist(s"s$p-$revision")

        // stop projections
        if (n == numberOfChanges / 2) {
          val probe = createTestProbe()
          projections.foreach { ref =>
            ref ! ProjectionBehavior.Stop
            probe.expectTerminated(ref)
          }
        }

        // resume projections again
        if (n == (numberOfChanges / 2) + 20)
          startProjections(entityType, projectionName, nrOfProjections = 4, handlers)

        if (n % 10 == 0)
          Thread.sleep(50)
        else if (n % 25 == 0)
          Thread.sleep(1500)

        n += 1
      }

      handlers.foreach {
        case (projectionId, handler) =>
          (0 until numberOfEntities).foreach { p =>
            val persistenceId = PersistenceId(entityType, s"p$p")
            val slice = DurableStateSourceProvider.sliceForPersistenceId(
              system,
              R2dbcDurableStateStore.Identifier,
              persistenceId.id)
            withClue(s"projectionId $projectionId, persistenceId $persistenceId, slice $slice: ") {
              if (handler.sliceRange.contains(slice)) {
                eventually {
                  val updates = handler.processed.collect {
                    case upd: UpdatedDurableState[String] if upd.persistenceId == persistenceId.id => upd
                  }
                  val revision = revisionPerEntity(p)
                  updates.last.revision shouldBe revision
                  updates.last.value shouldBe s"s$p-$revision"
                  // processed events in right order
                  updates shouldBe updates.sortBy(_.revision)
                }
              }
            }
          }
      }

      projections.foreach(_ ! ProjectionBehavior.Stop)
    }
  }

}
