/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.projection.grpc.producer

import java.util.UUID

import scala.concurrent.Future
import scala.concurrent.duration._

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Behavior
import pekko.grpc.GrpcClientSettings
import pekko.http.scaladsl.Http
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.SnapshotCompleted
import pekko.persistence.typed.scaladsl.Effect
import pekko.persistence.typed.scaladsl.EventSourcedBehavior
import pekko.projection.ProjectionBehavior
import pekko.projection.ProjectionId
import pekko.projection.eventsourced.scaladsl.EventSourcedProvider
import pekko.projection.grpc.TestContainerConf
import pekko.projection.grpc.TestDbLifecycle
import pekko.projection.grpc.consumer.GrpcQuerySettings
import pekko.projection.grpc.consumer.scaladsl.GrpcReadJournal
import pekko.projection.grpc.producer.scaladsl.EventProducer
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource
import pekko.projection.grpc.producer.scaladsl.EventProducer.Transformation
import pekko.projection.r2dbc.scaladsl.R2dbcProjection
import pekko.projection.scaladsl.Handler
import org.scalatest.wordspec.AnyWordSpecLike

object SnapshotProducerEndToEndSpec {

  val config: Config = ConfigFactory.parseString("""
    pekko.persistence.r2dbc {
      journal.publish-events = off
      query {
        refresh-interval = 100 millis
        start-from-snapshot.enabled = on
      }
      # defaults to the query setting, but that is already resolved in TestContainerConf
      snapshot.start-from-snapshot.enabled = on
    }
    """)

  private final case class Processed(persistenceId: String, sequenceNr: Long, event: String, fromSnapshot: Boolean)

  private final case class Write(event: String, replyTo: ActorRef[Done])

  /** Concatenates the events, and stores a snapshot for events that end with "!". */
  private def entity(pid: PersistenceId, snapshots: ActorRef[Long]): Behavior[Write] =
    EventSourcedBehavior[Write, String, String](
      pid,
      "",
      (_, command) => Effect.persist(command.event).thenRun(_ => command.replyTo ! Done),
      (state, event) => state + event)
      .snapshotWhen((_, event, _) => event.endsWith("!"))
      .receiveSignal { case (_, SnapshotCompleted(metadata)) => snapshots ! metadata.sequenceNr }
}

class SnapshotProducerEndToEndSpec(testContainerConf: TestContainerConf)
    extends ScalaTestWithActorTestKit(SnapshotProducerEndToEndSpec.config.withFallback(testContainerConf.config))
    with AnyWordSpecLike
    with TestDbLifecycle
    with LogCapturing {
  import SnapshotProducerEndToEndSpec._

  def this() = this(new TestContainerConf)

  override def typedSystem: ActorSystem[?] = system

  override protected def afterAll(): Unit = {
    super.afterAll()
    testContainerConf.stop()
  }

  private val maxWait = 15.seconds

  private def storedOffsets(id: ProjectionId): Set[(String, Long)] =
    r2dbcExecutor
      .select("read stored offsets")(
        _.createStatement(
          s"SELECT persistence_id, seq_nr FROM ${r2dbcProjectionSettings.timestampOffsetTableWithSchema} " +
          "WHERE projection_name = $1 AND projection_key = $2")
          .bind(0, id.name)
          .bind(1, id.key),
        row => (row.get(0, classOf[String]), row.get(1, classOf[java.lang.Long]).longValue))
      .futureValue
      .toSet

  "A gRPC projection of a producer that starts from snapshots" must {

    "receive snapshots from the R2DBC journal, without and with a stored offset" in {
      val entityType = "SnapshotProducer-" + UUID.randomUUID()
      val streamId = "snapshot-producer-e2e"
      val projectionId = ProjectionId(entityType, "0-1023")
      val snapshotPid = PersistenceId(entityType, "with-snapshot")
      val plainPid = PersistenceId(entityType, "without-snapshot")

      val snapshots = createTestProbe[Long]()
      val ack = createTestProbe[Done]()
      val snapshotEntity = spawn(entity(snapshotPid, snapshots.ref))
      val plainEntity = spawn(entity(plainPid, snapshots.ref))
      def write(to: ActorRef[Write], events: String*): Unit =
        events.foreach { event =>
          to ! Write(event, ack.ref)
          ack.expectMessage(Done)
        }

      val source =
        EventProducerSource(entityType, streamId, Transformation.identity, EventProducerSettings(system))
          .withStartingFromSnapshots((state: String) => s"snapshot:$state")
      val binding =
        Http().newServerAt("127.0.0.1", 0).bind(EventProducer.grpcServiceHandler(source)).futureValue
          .addToCoordinatedShutdown(3.seconds)

      val journal = GrpcReadJournal(
        GrpcQuerySettings(streamId),
        GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort).withTls(false),
        protobufDescriptors = Nil)

      val processed = createTestProbe[Processed]()
      def startProjection(): ActorRef[ProjectionBehavior.Command] =
        spawn(
          ProjectionBehavior(
            R2dbcProjection
              .atLeastOnceAsync(
                projectionId,
                settings = None,
                sourceProvider = EventSourcedProvider.eventsBySlices[String](system, journal, streamId, 0, 1023),
                handler = () =>
                  new Handler[EventEnvelope[String]] {
                    override def process(envelope: EventEnvelope[String]): Future[Done] = {
                      processed.ref ! Processed(
                        envelope.persistenceId,
                        envelope.sequenceNr,
                        envelope.event,
                        fromSnapshot = envelope.source == "SN")
                      Future.successful(Done)
                    }
                  })
              .withSaveOffset(afterEnvelopes = 1, afterDuration = 100.millis)))
      def stopProjection(projection: ActorRef[ProjectionBehavior.Command]): Unit = {
        projection ! ProjectionBehavior.Stop
        processed.expectTerminated(projection, maxWait)
      }

      write(plainEntity, "x")
      write(snapshotEntity, "a", "b!")
      snapshots.expectMessage(2L)
      write(snapshotEntity, "c")

      // Without a stored offset. The snapshot is received first and replaces the events 1 and 2.
      val firstRun = startProjection()
      processed.receiveMessages(3, maxWait) shouldBe Seq(
        Processed(snapshotPid.id, 2L, "snapshot:ab!", fromSnapshot = true),
        Processed(plainPid.id, 1L, "x", fromSnapshot = false),
        Processed(snapshotPid.id, 3L, "c", fromSnapshot = false))
      val offsetsBeforeRestart = Set((snapshotPid.id, 2L), (plainPid.id, 1L), (snapshotPid.id, 3L))
      processed.awaitAssert(storedOffsets(projectionId) shouldBe offsetsBeforeRestart, maxWait)
      stopProjection(firstRun)

      // While the projection is stopped the stored offset falls behind a newer snapshot.
      write(snapshotEntity, "d")
      write(plainEntity, "y")
      write(snapshotEntity, "e!")
      snapshots.expectMessage(5L)
      write(snapshotEntity, "f")

      // The snapshot is accepted although the events 4 and 5 were skipped.
      val secondRun = startProjection()
      processed.receiveMessages(3, maxWait) shouldBe Seq(
        Processed(snapshotPid.id, 5L, "snapshot:ab!cde!", fromSnapshot = true),
        Processed(plainPid.id, 2L, "y", fromSnapshot = false),
        Processed(snapshotPid.id, 6L, "f", fromSnapshot = false))
      processed.awaitAssert(
        storedOffsets(projectionId) shouldBe
        offsetsBeforeRestart ++ Set((snapshotPid.id, 5L), (plainPid.id, 2L), (snapshotPid.id, 6L)),
        maxWait)
      stopProjection(secondRun)
      processed.expectNoMessage(100.millis)
    }
  }
}
