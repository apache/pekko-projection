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

package org.apache.pekko.projection.r2dbc

import java.util.UUID

import scala.concurrent.{ Await, Future }
import scala.concurrent.duration._

import com.typesafe.config.ConfigFactory
import org.apache.pekko.Done
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.{ ActorRef, Behavior }
import org.apache.pekko.persistence.Persistence
import org.apache.pekko.persistence.query.typed.EventEnvelope
import org.apache.pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import org.apache.pekko.persistence.typed.{ PersistenceId, SnapshotCompleted }
import org.apache.pekko.persistence.typed.scaladsl.{ Effect, EventSourcedBehavior }
import org.apache.pekko.projection.ProjectionId
import org.apache.pekko.projection.eventsourced.scaladsl.EventSourcedProvider
import org.apache.pekko.projection.r2dbc.scaladsl.{ R2dbcHandler, R2dbcProjection, R2dbcSession }
import org.apache.pekko.stream.KillSwitches
import org.apache.pekko.stream.scaladsl.{ Keep, Sink }
import org.scalatest.wordspec.AnyWordSpecLike

object SnapshotSequenceProjectionSpec {
  val config = ConfigFactory.load(ConfigFactory.parseString("""
    pekko.persistence.snapshot-store.plugin = "pekko.persistence.r2dbc.snapshot"
    pekko.persistence.r2dbc.query.start-from-snapshot.enabled = true
    pekko.persistence.r2dbc.query.refresh-interval = 100 ms
    pekko.persistence.r2dbc.journal.publish-events = off
  """).withFallback(TestConfig.unresolvedConfig))

  final case class Write(event: String, replyTo: ActorRef[Done])
  def writer(id: PersistenceId, snapshotAt: Option[Long], snapshots: ActorRef[Long]): Behavior[Write] =
    EventSourcedBehavior[Write, String, String](
      id,
      "",
      (_, cmd) => Effect.persist(cmd.event).thenRun(_ => cmd.replyTo ! Done),
      (state, event) => state + event)
      .snapshotWhen((_, _, seqNr) => snapshotAt.contains(seqNr))
      .receiveSignal { case (_, SnapshotCompleted(metadata)) => snapshots ! metadata.sequenceNr }
}

class SnapshotSequenceProjectionSpec
    extends ScalaTestWithActorTestKit(SnapshotSequenceProjectionSpec.config) with AnyWordSpecLike {
  import SnapshotSequenceProjectionSpec._

  private val maxWait = 15.seconds

  "An exactly-once projection starting from a snapshot" must {
    for (seqNr <- Seq(1L, 3L)) {
      s"pass the state at sequence $seqNr to the handler and commit its offset" in {
        // This check reads the committed offsets on a separate PostgreSQL connection.
        assume(system.settings.config.getString("pekko.projection.r2dbc.dialect") == "postgres")
        val entity = "SnapshotSequence-" + UUID.randomUUID()
        val id = ProjectionId(entity, "test")
        val persistence = Persistence(system)
        // With more ids than slices, at least one pair shares a slice. The tail does not depend on the snapshot pid.
        val bySlice = (0 to persistence.numberOfSlices).map(n => PersistenceId(entity, n.toString))
          .groupBy(pid => persistence.sliceForPersistenceId(pid.id))
        val (slice, peers) = bySlice.iterator.find(_._2.size >= 2).get
        val snapshotPid = peers(0)
        val tailPid = peers(1)

        val snapshots = createTestProbe[Long]()
        val ack = createTestProbe[Done]()
        val snapshotWriter = spawn(writer(snapshotPid, Some(seqNr), snapshots.ref))
        val events = if (seqNr == 1) List("red") else List("red", "green", "blue")
        events.foreach { event =>
          snapshotWriter ! Write(event, ack.ref)
          ack.expectMessage(Done)
        }
        snapshots.expectMessage(seqNr)
        // Also verify that ordinary strict-sequence events immediately following the snapshot are accepted.
        snapshotWriter ! Write("after", ack.ref)
        ack.expectMessage(Done)
        spawn(writer(tailPid, None, snapshots.ref)) ! Write("tail", ack.ref)
        ack.expectMessage(Done)

        val handled = createTestProbe[(String, Long, String)]()
        val received = new java.util.concurrent.ConcurrentLinkedQueue[(String, Long, String)]()
        val provider = EventSourcedProvider.eventsBySlicesStartingFromSnapshots[String, String](
          system, R2dbcReadJournal.Identifier, entity, slice, slice)(state => "snapshot:" + state)
        val projection = R2dbcProjection.exactlyOnce(id, None, provider,
          () =>
            new R2dbcHandler[EventEnvelope[String]] {
              override def process(session: R2dbcSession, e: EventEnvelope[String]): Future[Done] = {
                received.add((e.persistenceId, e.sequenceNr, e.event))
                if (e.persistenceId == tailPid.id) handled.ref ! ((e.persistenceId, e.sequenceNr, e.event))
                Future.successful(Done)
              }
            })
        val ((stopped, kill), stream) = projection.mappedSource()
          .viaMat(KillSwitches.single)(Keep.both).toMat(Sink.ignore)(Keep.both).run()
        def offsets() = Await.result(R2dbcSession.withSession(system) { s =>
            val offsetTable = R2dbcProjectionSettings(system).timestampOffsetTableWithSchema
            val query = s.createStatement(
              s"SELECT persistence_id, seq_nr FROM $offsetTable WHERE projection_name = $$1 AND projection_key = $$2")
              .bind(0, id.name).bind(1, id.key)
            s.select(query)(r => (r.get(0, classOf[String]), r.get(1, classOf[java.lang.Long]).longValue))
          }, maxWait)
        try {
          handled.expectMessage(maxWait, (tailPid.id, 1L, "tail"))
          // A handler callback alone is not commit evidence. Wait for the independent tail's durable checkpoint.
          handled.awaitAssert(assert(offsets().contains((tailPid.id, 1L))), maxWait, 75.millis)
        } finally {
          kill.shutdown()
          Await.result(stream, maxWait)
          Await.result(stopped, maxWait)
        }
        val payload = if (seqNr == 1L) "snapshot:red" else "snapshot:redgreenblue"
        import scala.jdk.CollectionConverters._
        withClue(s"Committed offsets: ${offsets()}: ") {
          received.asScala.toVector shouldBe
          Vector((snapshotPid.id, seqNr, payload), (snapshotPid.id, seqNr + 1L, "after"), (tailPid.id, 1L, "tail"))
          offsets().toSet shouldBe Set((snapshotPid.id, seqNr), (snapshotPid.id, seqNr + 1L), (tailPid.id, 1L))
        }
      }
    }
  }
}
