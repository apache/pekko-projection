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

package org.apache.pekko.projection.grpc.internal

import java.time.Instant

import scala.collection.immutable
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.Success
import scala.util.Try

import com.google.protobuf.timestamp.Timestamp
import io.grpc.Status

import org.apache.pekko
import pekko.Done
import pekko.actor.ActorRef
import pekko.actor.testkit.typed.scaladsl.ActorTestKit
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.Behaviors
import pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import pekko.cluster.sharding.typed.scaladsl.Entity
import pekko.cluster.typed.Cluster
import pekko.cluster.typed.Join
import pekko.grpc.GrpcClientSettings
import pekko.grpc.GrpcServiceException
import pekko.grpc.scaladsl.MetadataBuilder
import pekko.persistence.AtomicWrite
import pekko.persistence.FilteredPayload
import pekko.persistence.PersistentRepr
import pekko.persistence.SerializedEvent
import pekko.persistence.journal.AsyncWriteJournal
import pekko.persistence.journal.Tagged
import pekko.persistence.typed.ReplicaId
import pekko.persistence.typed.ReplicationId
import pekko.persistence.typed.internal.PublishedEventImpl
import pekko.persistence.typed.internal.ReplicatedEventMetadata
import pekko.persistence.typed.internal.VersionVector
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination.Transformation
import pekko.projection.grpc.internal.proto.ConsumeEventIn
import pekko.projection.grpc.internal.proto.ConsumeEventOut
import pekko.projection.grpc.internal.proto.ConsumerEventAck
import pekko.projection.grpc.internal.proto.ConsumerEventInit
import pekko.projection.grpc.internal.proto.ConsumerEventStart
import pekko.projection.grpc.internal.proto.Event
import pekko.projection.grpc.internal.proto.FilteredEvent
import pekko.projection.grpc.internal.proto.KeepAlive
import pekko.projection.grpc.internal.proto.Offset
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.replication.scaladsl.Replica
import pekko.projection.grpc.replication.scaladsl.ReplicationProjectionProvider
import pekko.projection.grpc.replication.scaladsl.ReplicationSettings
import pekko.serialization.SerializationExtension
import pekko.stream.scaladsl.Keep
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

object EventPusherConsumerServiceSpec {
  final case class WriteAttempt(repr: PersistentRepr, stored: Promise[Unit])

  /** Hands over each write to the test, which decides when it is stored. */
  class ManualJournal extends AsyncWriteJournal {
    override def asyncWriteMessages(messages: immutable.Seq[AtomicWrite]): Future[immutable.Seq[Try[Unit]]] = {
      import context.dispatcher
      Future
        .traverse(messages.flatMap(_.payload)) { repr =>
          val attempt = WriteAttempt(repr, Promise[Unit]())
          context.system.eventStream.publish(attempt)
          attempt.stored.future
        }
        .map(_ => messages.map(_ => Success(())))
    }

    override def asyncDeleteMessagesTo(persistenceId: String, toSequenceNr: Long): Future[Unit] =
      Future.successful(())

    override def asyncReplayMessages(persistenceId: String, fromSequenceNr: Long, toSequenceNr: Long, max: Long)(
        recoveryCallback: PersistentRepr => Unit): Future[Unit] = Future.successful(())

    override def asyncReadHighestSequenceNr(persistenceId: String, fromSequenceNr: Long): Future[Long] =
      Future.successful(0L)
  }

  private val config = ConfigFactory.parseString(s"""
    test.manual-journal.class = "${classOf[ManualJournal].getName}"
    pekko.actor.allow-java-serialization = off
    """)

  private val clusterConfig = ConfigFactory.parseString("""
    pekko.actor.provider = cluster
    pekko.cluster.jmx.enabled = off
    pekko.remote.artery.canonical.hostname = "127.0.0.1"
    pekko.remote.artery.canonical.port = 0
    """)
}

class EventPusherConsumerServiceSpec
    extends ScalaTestWithActorTestKit(EventPusherConsumerServiceSpec.config)
    with AnyWordSpecLike
    with LogCapturing {
  import EventPusherConsumerServiceSpec._

  private val serialization = new ProtoAnySerialization(system)
  private val offset = Some(Offset(Some(Timestamp(Instant.ofEpochSecond(17)))))
  private val streamId = "stream"

  private def in(message: ConsumeEventIn.Message): ConsumeEventIn = ConsumeEventIn(message)

  private def event(pid: String, seqNr: Long, payload: Any = "event", source: String = ""): ConsumeEventIn =
    in(
      ConsumeEventIn.Message.Event(
        Event(pid, seqNr, offset = offset, payload = Some(serialization.serialize(payload)), source = source,
          tags = Seq("tag"))))

  private def filteredEvent(pid: String, seqNr: Long): ConsumeEventIn =
    in(ConsumeEventIn.Message.FilteredEvent(FilteredEvent(pid, seqNr, offset = offset)))

  private def init(streamId: String = streamId): ConsumeEventIn =
    in(ConsumeEventIn.Message.Init(ConsumerEventInit("origin", streamId)))

  private def ack(pid: String, seqNr: Long): ConsumeEventOut =
    ConsumeEventOut(ConsumeEventOut.Message.Ack(ConsumerEventAck(pid, seqNr)))

  private val destination = EventProducerPushDestination(streamId, Nil).withJournalPluginId("test.manual-journal")

  private def connect(destination: EventProducerPushDestination = destination)
      : (TestPublisher.Probe[ConsumeEventIn], TestSubscriber.Probe[ConsumeEventOut]) = {
    val service = new EventPusherConsumerServiceImpl(Set(destination), ProtoAnySerialization.Prefer.Scala)
    val metadata = new MetadataBuilder().addText("secret", "open").build()
    TestSource[ConsumeEventIn]()
      .viaMat(pekko.stream.scaladsl.Flow[ConsumeEventIn])(Keep.left)
      .toMat(pekko.stream.scaladsl.Sink.asPublisher(fanout = false))(Keep.both)
      .run() match {
      case (events, publisher) =>
        val responses = service
          .consumeEvent(pekko.stream.scaladsl.Source.fromPublisher(publisher), metadata)
          .runWith(TestSink())
        responses.request(100)
        (events, responses)
    }
  }

  private def expectStatus(responses: TestSubscriber.Probe[ConsumeEventOut], code: Status.Code): Unit =
    responses.expectError() match {
      case e: GrpcServiceException => e.status.getCode shouldBe code
      case other                   => fail(other)
    }

  private def writes(): pekko.testkit.TestProbe = {
    val probe = pekko.testkit.TestProbe()(system.classicSystem)
    system.classicSystem.eventStream.subscribe(probe.ref: ActorRef, classOf[WriteAttempt])
    probe
  }

  "The event push consumer service" should {

    "acknowledge an event only after it has been stored" in {
      val journal = writes()
      val (events, responses) = connect()
      events.sendNext(init())
      responses.expectNext(ConsumeEventOut(ConsumeEventOut.Message.Start(ConsumerEventStart())))
      events.sendNext(event("Test|a", 1))

      val write = journal.expectMsgType[WriteAttempt]
      write.repr.persistenceId shouldBe "Test|a"
      write.repr.sequenceNr shouldBe 1L
      responses.expectNoMessage(200.millis)

      write.stored.success(())
      responses.expectNext(ack("Test|a", 1))
    }

    "store the serialized event when there is no transformation" in {
      val journal = writes()
      val (events, responses) = connect()
      events.sendNext(init())
      responses.expectNext()
      events.sendNext(event("Test|i", 1))

      val write = journal.expectMsgType[WriteAttempt]
      write.repr.payload match {
        case Tagged(serialized: SerializedEvent, tags) =>
          tags shouldBe Set("tag")
          SerializationExtension(system.classicSystem)
            .deserialize(serialized.bytes, serialized.serializerId, serialized.serializerManifest)
            .get shouldBe "event"
        case other => fail(s"Unexpected payload [$other]")
      }
      write.stored.success(())
      responses.expectNext(ack("Test|i", 1))
    }

    "store the deserialized event when there is a transformation, also if it doesn't change the event" in {
      val journal = writes()
      val (events, responses) =
        connect(destination.withTransformation(Transformation.identity.registerOrElsePayloadMapper(_.eventOption)))
      events.sendNext(init())
      responses.expectNext()
      events.sendNext(event("Test|j", 1))

      val write = journal.expectMsgType[WriteAttempt]
      write.repr.payload shouldBe Tagged("event", Set("tag"))
      write.stored.success(())
      responses.expectNext(ack("Test|j", 1))
    }

    "fail the stream without storing the event when its serializer is unknown" in {
      val journal = writes()
      val (events, responses) = connect()
      events.sendNext(init())
      responses.expectNext()
      events.sendNext(
        event("Test|k", 1, com.google.protobuf.any.Any("ser.pekko.io/987654321", com.google.protobuf.ByteString.EMPTY)))
      responses.expectError()
      journal.expectNoMessage(100.millis)
    }

    "acknowledge in the order the events were received" in {
      val journal = writes()
      val (events, responses) = connect()
      events.sendNext(init())
      responses.expectNext()
      events.sendNext(event("Test|b1", 1))
      events.sendNext(event("Test|b2", 1))
      val attempts =
        journal.receiveN(2).map { case w: WriteAttempt => w.repr.persistenceId -> w }.toMap

      attempts("Test|b2").stored.success(())
      responses.expectNoMessage(200.millis)
      attempts("Test|b1").stored.success(())
      responses.expectNext(ack("Test|b1", 1), ack("Test|b2", 1))
    }

    "store the events of an entity one at a time" in {
      val journal = writes()
      val (events, responses) = connect()
      events.sendNext(init())
      responses.expectNext()
      events.sendNext(event("Test|c", 1))
      events.sendNext(event("Test|c", 2))
      val first = journal.expectMsgType[WriteAttempt]
      first.repr.sequenceNr shouldBe 1L
      journal.expectNoMessage(200.millis)
      first.stored.success(())
      val second = journal.expectMsgType[WriteAttempt]
      second.repr.sequenceNr shouldBe 2L
      second.stored.success(())
      responses.expectNext(ack("Test|c", 1), ack("Test|c", 2))
    }

    "fail the stream without acknowledging when an event can't be stored" in {
      val journal = writes()
      val (events, responses) = connect()
      events.sendNext(init())
      responses.expectNext()
      events.sendNext(event("Test|d", 1))
      journal.expectMsgType[WriteAttempt].stored.failure(new RuntimeException("db down"))
      responses.expectError()
    }

    "store filtered events without payload" in {
      val journal = writes()
      val (events, responses) = connect()
      events.sendNext(init())
      responses.expectNext()
      events.sendNext(filteredEvent("Test|e", 1))
      val write = journal.expectMsgType[WriteAttempt]
      write.repr.payload shouldBe FilteredPayload
      write.stored.success(())
      responses.expectNext(ack("Test|e", 1))
    }

    "map persistence id also for filtered events, and acknowledge the original persistence id" in {
      val journal = writes()
      val (events, responses) = connect(
        destination.withTransformationForOrigin((origin, metadata) =>
          Transformation.identity
            .registerPersistenceIdMapper(env =>
              s"${env.persistenceId}-$origin-${metadata.getText("secret").getOrElse("")}")
            .registerMapper((s: String) => Some(s.toUpperCase))))
      events.sendNext(init())
      responses.expectNext()
      events.sendNext(event("Test|f", 1))
      events.sendNext(filteredEvent("Test|f", 2))

      val first = journal.expectMsgType[WriteAttempt]
      first.repr.persistenceId shouldBe "Test|f-origin-open"
      first.repr.payload shouldBe Tagged("EVENT", Set("tag"))
      first.stored.success(())
      val second = journal.expectMsgType[WriteAttempt]
      second.repr.persistenceId shouldBe "Test|f-origin-open"
      second.stored.success(())
      responses.expectNext(ack("Test|f", 1), ack("Test|f", 2))
    }

    "send the filters to the producer and ignore keep alive messages" in {
      val (events, responses) =
        connect(destination.withConsumerFilters(List(ConsumerFilter.ExcludeTags(Set("tag")))))
      events.sendNext(init())
      responses.expectNext().getStart.filter.map(_.getExcludeTags.tags) shouldBe Seq(Seq("tag"))
      events.sendNext(in(ConsumeEventIn.Message.KeepAlive(KeepAlive())))
      responses.expectNoMessage(100.millis)
      events.sendComplete()
      responses.expectComplete()
    }

    "send the replica info to the producer when the destination is a replicated entity" in {
      val replicationSettings = ReplicationSettings[String](
        streamId,
        ReplicaId("cloud1"),
        EventProducerSettings(system),
        Set(Replica(ReplicaId("cloud2"), 1, GrpcClientSettings.connectToServiceAt("127.0.0.1", 1).withTls(false))),
        1.second,
        1,
        // never used, the projection is not started in this test
        null: ReplicationProjectionProvider)
      val (events, responses) = connect(destination.withEdgeReplication(replicationSettings))
      events.sendNext(init())
      val replicaInfo = responses.expectNext().getStart.getReplicaInfo
      replicaInfo.replicaId shouldBe "cloud1"
      replicaInfo.otherReplicaIds shouldBe Seq("cloud2")
      events.sendComplete()
      responses.expectComplete()

      // not for other destinations
      val (plainEvents, plainResponses) = connect()
      plainEvents.sendNext(init())
      plainResponses.expectNext().getStart.replicaInfo shouldBe empty
      plainEvents.sendComplete()
      plainResponses.expectComplete()
    }

    "send the deserialized event to the replicated entity" in {
      val kit = ActorTestKit("event-pusher-replicated-entity", EventPusherConsumerServiceSpec.clusterConfig)
      try {
        val clusterSystem: ActorSystem[?] = kit.system
        val cluster = Cluster(clusterSystem)
        cluster.manager ! Join(cluster.selfMember.address)

        val entityType = "ReplicatedEntity"
        val replicationSettings = ReplicationSettings[Any](
          entityType,
          ReplicaId("cloud1"),
          EventProducerSettings(clusterSystem),
          Set.empty[Replica],
          10.seconds,
          1,
          // never used, the projection is not started in this test
          null: ReplicationProjectionProvider)
        val received = kit.createTestProbe[PublishedEventImpl]()
        ClusterSharding(clusterSystem).init(Entity(replicationSettings.entityTypeKey)(_ =>
          Behaviors.receiveMessage {
            case published: PublishedEventImpl =>
              received.ref ! published
              published.replyTo.foreach(_ ! Done)
              Behaviors.same
            case _ =>
              Behaviors.unhandled
          }))

        val service = new EventPusherConsumerServiceImpl(
          Set(EventProducerPushDestination(entityType, Nil)(clusterSystem).withEdgeReplication(replicationSettings)),
          ProtoAnySerialization.Prefer.Scala)(clusterSystem)
        val edgeReplica = ReplicaId("edge")
        val pid = ReplicationId(entityType, "a", edgeReplica).persistenceId.id
        val metadata = ReplicatedEventMetadata(edgeReplica, 1L, VersionVector.empty.updated("edge", 1L), false)
        val clusterSerialization = new ProtoAnySerialization(clusterSystem)
        val pushed = Event(pid, 1L, offset = offset, payload = Some(clusterSerialization.serialize("event")),
          metadata = Some(clusterSerialization.serialize(metadata)))

        val responses = service
          .consumeEvent(
            pekko.stream.scaladsl.Source(List(init(entityType), in(ConsumeEventIn.Message.Event(pushed)))),
            new MetadataBuilder().build())
          .runWith(TestSink())
        responses.request(100)
        responses.expectNext().message.isStart shouldBe true
        received.receiveMessage(10.seconds).event shouldBe "event"
        responses.expectNext(10.seconds, ack(pid, 1L))
        responses.expectComplete()
      } finally {
        kit.shutdownTestKit()
      }
    }

    "reject unknown stream id" in {
      val (events, responses) = connect()
      events.sendNext(init("other"))
      expectStatus(responses, Status.Code.PERMISSION_DENIED)
    }

    "reject when the interceptor fails, before anything is sent to the producer" in {
      val (events, responses) = connect(destination.withInterceptor { (interceptedStreamId, metadata) =>
        interceptedStreamId shouldBe streamId
        if (metadata.getText("secret").contains("other")) Future.successful(Done)
        else Future.failed(new GrpcServiceException(Status.UNAUTHENTICATED))
      })
      events.sendNext(init())
      expectStatus(responses, Status.Code.UNAUTHENTICATED)
    }

    "reject events without payload that are not filtered" in {
      val journal = writes()
      val (events, responses) = connect()
      events.sendNext(init())
      responses.expectNext()
      events.sendNext(in(ConsumeEventIn.Message.Event(Event("Test|g", 1, offset = offset))))
      expectStatus(responses, Status.Code.INVALID_ARGUMENT)
      journal.expectNoMessage(100.millis)
    }

    "reject when the first message is not init" in {
      val (events, responses) = connect()
      events.sendNext(event("Test|h", 1))
      expectStatus(responses, Status.Code.INVALID_ARGUMENT)
    }

    "require unique stream ids" in {
      intercept[IllegalArgumentException] {
        new EventPusherConsumerServiceImpl(
          Set(destination, destination.withConsumerFilters(Nil)),
          ProtoAnySerialization.Prefer.Scala)
      }.getMessage should include("duplicate stream id")
    }
  }
}
