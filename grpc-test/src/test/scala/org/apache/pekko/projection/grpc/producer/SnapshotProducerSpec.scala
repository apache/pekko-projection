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

import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.jdk.FutureConverters._

import io.grpc.Status

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ExtendedActorSystem
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.grpc.GrpcClientSettings
import pekko.http.scaladsl.Http
import pekko.persistence.Persistence
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.ReadJournalProvider
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.CurrentEventsByPersistenceIdStartingFromSnapshotQuery
import pekko.persistence.query.typed.scaladsl.CurrentEventsByPersistenceIdTypedQuery
import pekko.persistence.query.typed.scaladsl.EventTimestampQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceStartingFromSnapshotsQuery
import pekko.persistence.query.typed.scaladsl.LoadEventQuery
import pekko.projection.grpc.consumer.GrpcQuerySettings
import pekko.projection.grpc.consumer.scaladsl.GrpcReadJournal
import pekko.projection.grpc.internal.EventProducerServiceImpl
import pekko.projection.grpc.internal.ProtoAnySerialization
import pekko.projection.grpc.internal.proto
import pekko.projection.grpc.producer.javadsl.{ EventProducer => JEventProducer, EventProducerSource => JSource }
import pekko.projection.grpc.producer.javadsl.{ Transformation => JTransformation }
import pekko.projection.grpc.producer.scaladsl.EventProducer
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource
import pekko.projection.grpc.producer.scaladsl.EventProducer.Transformation
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source

import org.scalatest.BeforeAndAfterEach
import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

object SnapshotProducerSpec {
  private val entityType = "Cart"
  private val richPlugin = "snapshot-spec.rich"
  private val liveOnlyPlugin = "snapshot-spec.live-only"
  private val snapshotPid = "Cart|active"
  private val preFilteredPid = "Cart|prefiltered"
  private val replayPid = "Cart|replay"
  private val timestamp = Instant.ofEpochMilli(2100L)

  private val config = ConfigFactory.parseString(s"""
    pekko.http.server.enable-http2 = on
    $richPlugin.class = "${classOf[SnapshotJournalProvider].getName}"
    $liveOnlyPlugin.class = "${classOf[LiveOnlyJournalProvider].getName}"
    """)

  private final case class CartSnapshot(count: Int)
  private final case class LiveQuery(entityType: String, min: Int, max: Int, offset: Offset, fromSnapshot: Boolean)
  private final case class ReplayQuery(pid: String, from: Long, to: Long, fromSnapshot: Boolean)

  // Stand-in for the storage plugin, not for the gRPC or replay code under test.
  private class LiveOnlyJournal(system: ExtendedActorSystem)
      extends EventsBySliceQuery
      with CurrentEventsByPersistenceIdTypedQuery
      with EventsBySliceStartingFromSnapshotsQuery
      with EventTimestampQuery
      with LoadEventQuery {
    private val persistence = Persistence(system)
    val liveQueries = new LinkedBlockingQueue[LiveQuery]()
    val replayQueries = new LinkedBlockingQueue[ReplayQuery]()
    @volatile var pausedLive: Option[Promise[EventEnvelope[String]]] = None
    @volatile var includePreFilteredInLive: Boolean = false

    override def sliceForPersistenceId(pid: String): Int = persistence.sliceForPersistenceId(pid)
    override def sliceRanges(numberOfRanges: Int): Seq[Range] = persistence.sliceRanges(numberOfRanges)

    private def envelope[E](
        pid: String,
        seqNr: Long,
        event: E,
        origin: String = "",
        tags: Set[String] = Set.empty): EventEnvelope[E] =
      EventEnvelope(
        TimestampOffset(timestamp, Map(pid -> seqNr)),
        pid,
        seqNr,
        event,
        timestamp.toEpochMilli,
        entityType,
        sliceForPersistenceId(pid),
        filtered = false,
        source = origin,
        tags = tags)

    protected final def preFilteredEnvelope[E](pid: String, seqNr: Long, origin: String = ""): EventEnvelope[E] =
      new EventEnvelope[E](
        TimestampOffset(timestamp, Map(pid -> seqNr)),
        pid,
        seqNr,
        None,
        timestamp.toEpochMilli,
        None,
        entityType,
        sliceForPersistenceId(pid),
        filtered = true,
        source = origin,
        tags = Set.empty)

    private def live[E](events: Source[EventEnvelope[E], NotUsed]): Source[EventEnvelope[E], NotUsed] =
      events.concat(Source.maybe[EventEnvelope[E]])

    override def eventsBySlices[E](entityType: String, minSlice: Int, maxSlice: Int, offset: Offset)
        : Source[EventEnvelope[E], NotUsed] = {
      liveQueries.add(LiveQuery(entityType, minSlice, maxSlice, offset, fromSnapshot = false))
      if (includePreFilteredInLive)
        live(Source(List(
          preFilteredEnvelope[E](preFilteredPid, 3L, "SN"),
          envelope("Cart|plain", 1L, "ordinary".asInstanceOf[E]))))
      else
        live(Source.single(envelope("Cart|plain", 1L, "ordinary".asInstanceOf[E])))
    }

    override def eventsBySlicesStartingFromSnapshots[S, E](
        entityType: String,
        minSlice: Int,
        maxSlice: Int,
        offset: Offset,
        transform: S => E): Source[EventEnvelope[E], NotUsed] = {
      liveQueries.add(LiveQuery(entityType, minSlice, maxSlice, offset, fromSnapshot = true))
      pausedLive match {
        case Some(gate) =>
          live(Source.future(gate.future).map(_.asInstanceOf[EventEnvelope[E]]))
        case None =>
          // Evaluate `seed` lazily upon stream materialization, as real journals do when reading snapshot rows.
          live(
            Source
              .lazySingle(() => seed(snapshotPid, transform))
              .concat(Source(List(
                envelope(snapshotPid, 8L, "hidden".asInstanceOf[E], tags = Set("hide")),
                envelope(snapshotPid, 9L, "change".asInstanceOf[E], tags = Set("ready")))))
              .mapMaterializedValue(_ => NotUsed))
      }
    }

    protected final def seed[S, E](pid: String, transform: S => E): EventEnvelope[E] = {
      val mapped = transform(CartSnapshot(12).asInstanceOf[S])
      new EventEnvelope[E](
        TimestampOffset(timestamp, Map(pid -> 7L)),
        pid,
        7L,
        Option(mapped),
        timestamp.toEpochMilli,
        Some("captured in a snapshot"),
        entityType,
        sliceForPersistenceId(pid),
        filtered = false,
        source = "SN",
        tags = Set("cart"))
    }

    final def welcomeEvent: EventEnvelope[String] = envelope("Cart|welcome", 1L, "welcome")

    override def currentEventsByPersistenceIdTyped[E](pid: String, from: Long, to: Long)
        : Source[EventEnvelope[E], NotUsed] = {
      replayQueries.add(ReplayQuery(pid, from, to, fromSnapshot = false))
      Source.single(envelope(pid, 4L, "old-event".asInstanceOf[E]))
    }

    override def timestampOf(pid: String, seqNr: Long): Future[Option[Instant]] =
      Future.successful(if (pid == snapshotPid && seqNr == 9L) Some(timestamp) else None)

    override def loadEnvelope[E](pid: String, seqNr: Long): Future[EventEnvelope[E]] =
      if (pid == snapshotPid && seqNr == 9L)
        Future.successful(envelope(pid, seqNr, "loaded".asInstanceOf[E]))
      else if (pid == preFilteredPid && seqNr == 3L)
        Future.successful(preFilteredEnvelope[E](pid, seqNr, "PS"))
      else
        Future.failed(new NoSuchElementException(s"$pid/$seqNr"))
  }

  private final class SnapshotJournal(system: ExtendedActorSystem)
      extends LiveOnlyJournal(system)
      with CurrentEventsByPersistenceIdStartingFromSnapshotQuery {
    override def currentEventsByPersistenceIdStartingFromSnapshot[S, E](
        pid: String,
        from: Long,
        to: Long,
        transform: S => E): Source[EventEnvelope[E], NotUsed] = {
      replayQueries.add(ReplayQuery(pid, from, to, fromSnapshot = true))
      Source.lazySingle(() => seed(pid, transform)).mapMaterializedValue(_ => NotUsed)
    }
  }

  final class SnapshotJournalProvider(system: ExtendedActorSystem) extends ReadJournalProvider {
    private val journal = new SnapshotJournal(system)
    override def scaladslReadJournal(): pekko.persistence.query.scaladsl.ReadJournal = journal
    override def javadslReadJournal(): pekko.persistence.query.javadsl.ReadJournal =
      new pekko.persistence.query.javadsl.ReadJournal {}
  }

  final class LiveOnlyJournalProvider(system: ExtendedActorSystem) extends ReadJournalProvider {
    private val journal = new LiveOnlyJournal(system)
    override def scaladslReadJournal(): pekko.persistence.query.scaladsl.ReadJournal = journal
    override def javadslReadJournal(): pekko.persistence.query.javadsl.ReadJournal =
      new pekko.persistence.query.javadsl.ReadJournal {}
  }
}

class SnapshotProducerSpec
    extends ScalaTestWithActorTestKit(SnapshotProducerSpec.config)
    with AnyWordSpecLike
    with BeforeAndAfterEach
    with LogCapturing {
  import SnapshotProducerSpec._

  // Keep future patience well above the HTTP/2 server termination deadline so slow CI runners do not race on cleanup.
  implicit override val patience: PatienceConfig =
    PatienceConfig(timeout = 20.seconds, interval = 50.millis)

  private def settings(pluginId: String = richPlugin): EventProducerSettings =
    EventProducerSettings(ConfigFactory.parseString(s"""query-plugin-id = "$pluginId"""")
      .withFallback(system.settings.config.getConfig("pekko.projection.grpc.producer")))

  private lazy val journal = PersistenceQuery(system).readJournalFor[SnapshotJournal](richPlugin)
  private lazy val protoAny = new ProtoAnySerialization(system)

  override protected def beforeEach(): Unit = {
    super.beforeEach()
    journal.pausedLive = None
    journal.includePreFilteredInLive = false
    journal.liveQueries.clear()
    journal.replayQueries.clear()
  }

  override protected def afterEach(): Unit = {
    journal.pausedLive = None
    journal.includePreFilteredInLive = false
    journal.liveQueries.clear()
    journal.replayQueries.clear()
    super.afterEach()
  }

  private def clientSettings(port: Int): GrpcClientSettings =
    GrpcClientSettings.connectToServiceAt("127.0.0.1", port).withTls(false)

  private def withReader[T](streamId: String, port: Int)(run: GrpcReadJournal => T): T = {
    val reader = GrpcReadJournal(GrpcQuerySettings(streamId), clientSettings(port), protobufDescriptors = Nil)
    try run(reader)
    finally reader.close().futureValue
  }

  private def withProducer[T](sources: Set[EventProducerSource])(run: Int => T): T = {
    val binding = Http().newServerAt("127.0.0.1", 0).bind(EventProducer.grpcServiceHandler(sources)).futureValue
    try run(binding.localAddress.getPort)
    finally binding.terminate(1.second).futureValue
  }

  private val transformSnapshot: CartSnapshot => String = snapshot => s"reset:${snapshot.count}"
  private val allow: EventEnvelope[String] => Boolean = env => !env.tags.contains("hide")

  "Snapshot gRPC producer" should {
    "stream a restored state and later events with the stored offset, without switching ordinary streams" in {
      val publicEvent = Transformation.empty.registerMapper[String, String](event => Some(s"public:$event"))
      val snapshot = EventProducerSource(entityType, "snapshots", publicEvent, settings())
        .withStartingFromSnapshots(transformSnapshot)
        .withProducerFilter(allow)
      val plain = EventProducerSource(entityType, "ordinary", Transformation.identity, settings())
      val slice = journal.sliceForPersistenceId(snapshotPid)
      val stored = TimestampOffset(Instant.ofEpochMilli(530L), Map("Cart|already-seen" -> 3L))

      withProducer(Set(snapshot, plain)) { port =>
        withReader("snapshots", port) { reader =>
          val envelopes = reader.eventsBySlices[String]("snapshots", slice, slice, stored)
            .take(2)
            .runWith(Sink.seq)
            .futureValue

          envelopes.map(_.event) shouldBe Seq("public:reset:12", "public:change")
          envelopes.map(_.sequenceNr) shouldBe Seq(7L, 9L)
          envelopes.head.persistenceId shouldBe snapshotPid
          envelopes.head.offset shouldBe TimestampOffset(timestamp, Map(snapshotPid -> 7L))
          envelopes.head.source shouldBe "SN"
          envelopes.head.tags shouldBe Set("cart")
          envelopes.head.eventMetadata shouldBe Some("captured in a snapshot")
          // The snapshot can be streamed at sequence 7 without a journal event at that sequence.
          reader.timestampOf(snapshotPid, 7L).futureValue shouldBe None
          val missing = reader.loadEnvelope[String](snapshotPid, 7L).failed.futureValue
          Status.fromThrowable(missing).getCode shouldBe Status.Code.NOT_FOUND
          reader.timestampOf(snapshotPid, 9L).futureValue shouldBe Some(timestamp)
          reader.loadEnvelope[String](snapshotPid, 9L).futureValue.event shouldBe "public:loaded"
        }
        withReader("ordinary", port) { reader =>
          val event = reader.eventsBySlices[String]("ordinary", 0, 1023, NoOffset).runWith(Sink.head).futureValue
          event.event shouldBe "ordinary"
          event.source shouldBe ""
        }
        withReader("missing-stream", port) { reader =>
          val unknownTimestamp = reader.timestampOf(snapshotPid, 9L).failed.futureValue
          Status.fromThrowable(unknownTimestamp).getCode shouldBe Status.Code.NOT_FOUND
        }
      }
      journal.liveQueries.poll() shouldBe LiveQuery(entityType, slice, slice, stored, fromSnapshot = true)
      journal.liveQueries.poll() shouldBe LiveQuery(entityType, 0, 1023, NoOffset, fromSnapshot = false)
    }

    "retain the origin of a snapshot that is filtered out by the transformation on live and replay streams" in {
      val withoutResets = Transformation.empty.registerMapper[String, String](event =>
        if (event.startsWith("reset:")) None else Some(event))
      val source = EventProducerSource(entityType, "filtered-snapshots", withoutResets, settings())
        .withStartingFromSnapshots(transformSnapshot)

      withProducer(Set(source)) { port =>
        withReader("filtered-snapshots", port) { reader =>
          val snapshot =
            reader.eventsBySlices[String]("filtered-snapshots", 0, 1023, NoOffset).runWith(Sink.head).futureValue
          snapshot.filtered shouldBe true
          snapshot.sequenceNr shouldBe 7L
          // needed by the offset store to accept the jump in sequence numbers
          snapshot.source shouldBe "SN"
        }

        val include = proto.FilterCriteria(proto.FilterCriteria.Message.IncludeEntityIds(
          proto.IncludeEntityIds(Seq(proto.EntityIdOffset("replay", 5L)))))
        val client = proto.EventProducerServiceClient(clientSettings(port))
        try {
          val requests = Source
            .single(proto.StreamIn(proto.StreamIn.Message.Init(
              proto.InitReq("filtered-snapshots", 0, 1023, filter = Seq(include)))))
            .concat(Source.maybe)
          val replayed = client.eventsBySlices().invoke(requests)
            .collect {
              case out if out.message.isFilteredEvent && out.getFilteredEvent.persistenceId == replayPid =>
                out.getFilteredEvent
            }
            .runWith(Sink.head)
            .futureValue
          replayed.seqNr shouldBe 7L
          replayed.source shouldBe "SN"
        } finally client.close().futureValue
      }
    }

    "evaluate producerFilter on live snapshots while allowing entity replay to emit the snapshot" in {
      // Only events tagged "ready" pass the live producerFilter; the initial snapshot (tagged "cart") is dropped live,
      // then replayed when the consumer sees seqNr 9 and requests replay from seqNr 1.
      val readyOnly: EventEnvelope[String] => Boolean = _.tags.contains("ready")
      val source = EventProducerSource(entityType, "deferred-snapshot", Transformation.identity, settings())
        .withStartingFromSnapshots(transformSnapshot)
        .withProducerFilter(readyOnly)

      withProducer(Set(source)) { port =>
        withReader("deferred-snapshot", port) { reader =>
          val firstLive =
            reader.eventsBySlices[String]("deferred-snapshot", 0, 1023, NoOffset).runWith(Sink.head).futureValue
          firstLive.sequenceNr shouldBe 9L
          firstLive.event shouldBe "change"
        }

        val include = proto.FilterCriteria(proto.FilterCriteria.Message.IncludeEntityIds(
          proto.IncludeEntityIds(Seq(proto.EntityIdOffset("active", 1L)))))
        val client = proto.EventProducerServiceClient(clientSettings(port))
        try {
          val requests = Source
            .single(proto.StreamIn(proto.StreamIn.Message.Init(
              proto.InitReq("deferred-snapshot", 0, 1023, filter = Seq(include)))))
            .concat(Source.maybe)
          val replayed = client.eventsBySlices().invoke(requests)
            .collect {
              case out if out.message.isEvent && out.getEvent.seqNr == 7L => out.getEvent
            }
            .runWith(Sink.head)
            .futureValue
          replayed.persistenceId shouldBe snapshotPid
          replayed.source shouldBe "SN"
          protoAny.deserialize(replayed.payload.get) shouldBe "reset:12"
        } finally client.close().futureValue
      }
    }

    "preserve pre-filtered journal envelopes on live streams and loadEvent" in {
      journal.includePreFilteredInLive = true
      val source = EventProducerSource(entityType, "prefiltered-stream", Transformation.identity, settings())

      withProducer(Set(source)) { port =>
        withReader("prefiltered-stream", port) { reader =>
          val envelopes = reader.eventsBySlices[String]("prefiltered-stream", 0, 1023, NoOffset)
            .take(2)
            .runWith(Sink.seq)
            .futureValue
          envelopes.head.persistenceId shouldBe preFilteredPid
          envelopes.head.sequenceNr shouldBe 3L
          envelopes.head.filtered shouldBe true
          envelopes.head.eventOption shouldBe None
          envelopes.head.source shouldBe "SN"
          envelopes(1).filtered shouldBe false
          envelopes(1).event shouldBe "ordinary"

          val loaded = reader.loadEnvelope[String](preFilteredPid, 3L).futureValue
          loaded.filtered shouldBe true
          loaded.eventOption shouldBe None
          loaded.source shouldBe "PS"
        }
      }
    }

    "choose snapshot or ordinary replay for the selected stream" in {
      val snapshot = EventProducerSource(entityType, "snapshots", Transformation.identity, settings())
        .withProducerFilter(allow)
        .withStartingFromSnapshots((s: CartSnapshot) => s"stale:${s.count}")
        .withStartingFromSnapshots(transformSnapshot)
      val plain = EventProducerSource(entityType, "ordinary", Transformation.identity, settings())
      val include = proto.FilterCriteria(proto.FilterCriteria.Message.IncludeEntityIds(
        proto.IncludeEntityIds(Seq(proto.EntityIdOffset("replay", 4L)))))
      val gate = Promise[EventEnvelope[String]]()

      def runReplay(port: Int, init: proto.InitReq, after: Option[proto.StreamIn]) = {
        val client = proto.EventProducerServiceClient(clientSettings(port))
        val requests = Source(List(proto.StreamIn(proto.StreamIn.Message.Init(init))) ++ after).concat(Source.maybe)
        val event = client.eventsBySlices().invoke(requests).map(_.getEvent)
          .filter(_.persistenceId == replayPid)
          .runWith(Sink.head)
        (client, event)
      }

      journal.pausedLive = Some(gate)
      withProducer(Set(snapshot, plain)) { port =>
        val explicitReplay = proto.StreamIn(proto.StreamIn.Message.Replay(
          proto.ReplayReq(Seq(proto.PersistenceIdSeqNr(replayPid, 5L)))))
        val (snapshotClient, snapshotEvent) = runReplay(port, proto.InitReq("snapshots", 0, 1023),
          Some(explicitReplay))
        try {
          journal.replayQueries.poll(5L, TimeUnit.SECONDS) shouldBe
          ReplayQuery(replayPid, 5L, Long.MaxValue, fromSnapshot = true)
          // The live source may already have demand when the replay request arrives. Let
          // that pull complete so the stage can deliver the replay to the next downstream pull.
          gate.success(journal.welcomeEvent)
          val restored = snapshotEvent.futureValue
          restored.seqNr shouldBe 7L
          restored.source shouldBe "SN"
          restored.tags shouldBe Seq("cart")
          restored.metadata.map(protoAny.deserialize) shouldBe Some("captured in a snapshot")
          protoAny.deserialize(restored.payload.get) shouldBe "reset:12"
          GrpcReadJournal.timestampOffset(restored.offset.get, restored.persistenceId, restored.seqNr) shouldBe
          TimestampOffset(timestamp, Map(replayPid -> 7L))
        } finally snapshotClient.close().futureValue

        val (plainClient, plainEvent) =
          runReplay(port, proto.InitReq("ordinary", 0, 1023, filter = Seq(include)), None)
        try {
          val replayed = plainEvent.futureValue
          replayed.seqNr shouldBe 4L
          replayed.source shouldBe ""
          journal.replayQueries.poll() shouldBe ReplayQuery(replayPid, 4L, Long.MaxValue, fromSnapshot = false)
        } finally plainClient.close().futureValue
      }
    }

    "use the Java source builder and handler without losing the Java predicate" in {
      val snapshotToEvent: java.util.function.Function[CartSnapshot, String] = snapshot => s"java:${snapshot.count}"
      val source = new JSource(entityType, "java-snapshot", JTransformation.identity, settings())
        .withProducerFilter[String]((env: EventEnvelope[String]) => allow(env))
        .withStartingFromSnapshots[CartSnapshot, String]((_: CartSnapshot) => "overwritten")
        .withStartingFromSnapshots[CartSnapshot, String](snapshotToEvent)
      val handler = JEventProducer.grpcServiceHandler(system, source)
      val binding = pekko.http.javadsl.Http.get(system).newServerAt("127.0.0.1", 0).bind(handler).asScala.futureValue
      try withReader("java-snapshot", binding.localAddress.getPort) { reader =>
          val events = reader.eventsBySlices[String]("java-snapshot", 0, 1023, NoOffset).map(_.event).take(2)
            .runWith(Sink.seq)
            .futureValue
          events shouldBe Seq("java:12", "change")
        }
      finally binding.terminate(java.time.Duration.ofSeconds(1L)).asScala.futureValue
    }

    "reject null snapshot transformations, null producer filters, and fail streams when a snapshot maps to null" in {
      intercept[IllegalArgumentException] {
        EventProducerSource(entityType, "null-filter", Transformation.identity, settings())
          .withProducerFilter[String](null)
      }.getMessage should include("Producer filter must not be null")

      intercept[IllegalArgumentException] {
        new JSource(entityType, "java-null-filter", JTransformation.identity, settings(), null)
      }.getMessage should include("Producer filter must not be null")

      intercept[IllegalArgumentException] {
        EventProducerSource(entityType, "null-transform", Transformation.identity, settings())
          .withStartingFromSnapshots[CartSnapshot, String](null)
      }.getMessage should include("Snapshot transformation must not be null")

      intercept[IllegalArgumentException] {
        new JSource(entityType, "java-null-transform", JTransformation.identity, settings())
          .withStartingFromSnapshots[CartSnapshot, String](null)
      }.getMessage should include("Snapshot transformation must not be null")

      val javaNullSource = new JSource(entityType, "java-null-snapshot", JTransformation.identity, settings())
        .withStartingFromSnapshots[CartSnapshot, String]((_: CartSnapshot) => null)
      val handler = JEventProducer.grpcServiceHandler(system, javaNullSource)
      val binding = pekko.http.javadsl.Http.get(system).newServerAt("127.0.0.1", 0).bind(handler).asScala.futureValue
      try withReader("java-null-snapshot", binding.localAddress.getPort) { reader =>
          val streamFailure =
            reader.eventsBySlices[String]("java-null-snapshot", 0, 1023, NoOffset).runWith(Sink.head).failed.futureValue
          streamFailure.getMessage should include("java-null-snapshot")
        }
      finally binding.terminate(java.time.Duration.ofSeconds(1L)).asScala.futureValue
    }

    "fail producer construction when a configured snapshot journal lacks snapshot replay or uses legacy queries" in {
      val source = EventProducerSource(entityType, "no-replay", Transformation.identity, settings(liveOnlyPlugin))
        .withStartingFromSnapshots(transformSnapshot)
      val error = intercept[IllegalArgumentException] {
        EventProducer.grpcServiceHandler(source)
      }
      error.getMessage should include("no-replay")
      error.getMessage should include(liveOnlyPlugin)
      error.getMessage should include("CurrentEventsByPersistenceIdStartingFromSnapshotQuery")

      val legacyError = intercept[IllegalArgumentException] {
        new EventProducerServiceImpl(
          system,
          Map("no-replay" -> journal),
          Map("no-replay" -> journal),
          Set(source),
          None)
      }
      legacyError.getMessage should include("no-replay")
    }
  }
}
