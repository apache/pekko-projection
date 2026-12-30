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

import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.grpc.GrpcClientSettings
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.ReplicaId
import pekko.persistence.typed.internal.ReplicatedEventMetadata
import pekko.persistence.typed.internal.VersionVector
import pekko.projection.ProjectionContext
import pekko.projection.grpc.internal.proto.ConsumeEventIn
import pekko.projection.grpc.internal.proto.ConsumeEventOut
import pekko.projection.grpc.internal.proto.ConsumerEventAck
import pekko.projection.grpc.internal.proto.ConsumerEventStart
import pekko.projection.grpc.internal.proto.Event
import pekko.projection.grpc.internal.proto.FilteredEvent
import pekko.projection.grpc.internal.proto.KeepAlive
import pekko.projection.grpc.internal.proto.ReplicaInfo
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.producer.javadsl.{ EventProducerPush => JavaEventProducerPush }
import pekko.projection.grpc.producer.javadsl.{ EventProducerSource => JavaEventProducerSource }
import pekko.projection.grpc.producer.javadsl.{ Transformation => JavaTransformation }
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource
import pekko.projection.grpc.producer.scaladsl.EventProducer.Transformation
import pekko.projection.grpc.producer.scaladsl.EventProducerPush
import pekko.projection.grpc.replication.internal.EventOriginFilter
import pekko.projection.internal.ProjectionContextImpl
import pekko.stream.scaladsl.Flow
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource

import org.scalatest.wordspec.AnyWordSpecLike

class EventPusherStageSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with LogCapturing {

  private val pid = "TestEntity|a"

  private def event(seqNr: Long): ConsumeEventIn =
    ConsumeEventIn(ConsumeEventIn.Message.Event(Event(pid, seqNr)))

  private def filteredEvent(seqNr: Long): ConsumeEventIn =
    ConsumeEventIn(ConsumeEventIn.Message.FilteredEvent(FilteredEvent(pid, seqNr)))

  private val keepAlive = ConsumeEventIn(ConsumeEventIn.Message.KeepAlive(KeepAlive()))

  private val startMessage = ConsumeEventOut(ConsumeEventOut.Message.Start(ConsumerEventStart()))

  private def ack(seqNr: Long): ConsumeEventOut =
    ConsumeEventOut(ConsumeEventOut.Message.Ack(ConsumerEventAck(pid, seqNr)))

  private def context(seqNr: Long): ProjectionContext =
    ProjectionContextImpl(TimestampOffset(Instant.EPOCH, Map(pid -> seqNr)), seqNr, null)

  private def replicatedEnvelope(originReplica: String): EventEnvelope[String] =
    new EventEnvelope[String](
      TimestampOffset(Instant.EPOCH, Map(pid -> 1L)),
      pid,
      1L,
      Some("event"),
      0L,
      Some(new ReplicatedEventMetadata(ReplicaId(originReplica), 1L, VersionVector.empty, concurrent = false)),
      "TestEntity",
      0,
      filtered = false,
      source = "",
      tags = Set.empty)

  private class Setup {
    val start: Promise[ConsumerEventStart] = Promise()
    private val received = Promise[TestSubscriber.Probe[ConsumeEventIn]]()
    private val responses = Promise[TestPublisher.Probe[ConsumeEventOut]]()

    val (events: TestPublisher.Probe[EventPusher.Outgoing], results: TestSubscriber.Probe[(Done, ProjectionContext)]) =
      TestSource[EventPusher.Outgoing]()
        .viaMat(new EventPusherStage(
          "stream",
          in =>
            in.viaMat(Flow.fromSinkAndSourceMat(TestSink[ConsumeEventIn](), TestSource[ConsumeEventOut]()) {
              (sink, source) =>
                received.success(sink)
                responses.success(source)
                source
            })((notUsed, _) => notUsed),
          start))((probe, _) => probe)
        .toMat(TestSink())((a, b) => (a, b))
        .run()

    val toConsumer: TestSubscriber.Probe[ConsumeEventIn] = received.future.futureValue
    val fromConsumer: TestPublisher.Probe[ConsumeEventOut] = responses.future.futureValue

    def send(seqNr: Long): Unit = events.sendNext((event(seqNr), Some(context(seqNr))))
  }

  "EventPusherStage" should {

    "not send events until the consumer has started" in new Setup {
      results.request(10)
      toConsumer.request(10)
      send(1)
      toConsumer.expectNoMessage(100.millis)

      fromConsumer.sendNext(startMessage)
      toConsumer.expectNext(event(1))
      start.future.futureValue shouldBe ConsumerEventStart()
    }

    "not emit an event until it is acknowledged" in new Setup {
      results.request(10)
      toConsumer.request(10)
      fromConsumer.sendNext(startMessage)
      send(1)
      events.sendNext((filteredEvent(2), Some(context(2))))
      toConsumer.expectNext(event(1), filteredEvent(2))
      results.expectNoMessage(100.millis)

      fromConsumer.sendNext(ack(1))
      results.expectNext((Done, context(1)))
      results.expectNoMessage(100.millis)
      fromConsumer.sendNext(ack(2))
      results.expectNext((Done, context(2)))
    }

    "not expect keep alive messages to be acknowledged" in new Setup {
      results.request(10)
      toConsumer.request(10)
      fromConsumer.sendNext(startMessage)
      events.sendNext((keepAlive, None))
      send(1)
      toConsumer.expectNext(keepAlive, event(1))
      fromConsumer.sendNext(ack(1))
      results.expectNext((Done, context(1)))
    }

    "fail when a previous event has not been acknowledged" in new Setup {
      results.request(10)
      toConsumer.request(10)
      fromConsumer.sendNext(startMessage)
      send(1)
      send(2)
      toConsumer.expectNext(event(1), event(2))
      fromConsumer.sendNext(ack(2))
      results.expectError().getMessage should include("expected persistenceId [TestEntity|a] with seqNr [1]")
    }

    "fail when an event that was not sent is acknowledged" in new Setup {
      results.request(10)
      fromConsumer.sendNext(startMessage)
      fromConsumer.sendNext(ack(1))
      results.expectError().getMessage should include("no events in flight")
    }

    "wait for outstanding acknowledgements when completed" in new Setup {
      results.request(10)
      toConsumer.request(10)
      fromConsumer.sendNext(startMessage)
      send(1)
      events.sendComplete()
      toConsumer.expectNext(event(1))
      toConsumer.expectComplete()
      results.expectNoMessage(100.millis)

      fromConsumer.sendNext(ack(1))
      results.expectNext((Done, context(1)))
      fromConsumer.sendComplete()
      results.expectComplete()
    }

    "fail when the consumer completes while the producer is running" in new Setup {
      results.request(10)
      fromConsumer.sendNext(startMessage)
      fromConsumer.sendComplete()
      results.expectError().getMessage should include("Consumer completed the event push stream")
    }

    "fail when the consumer completes without acknowledging all events" in new Setup {
      results.request(10)
      toConsumer.request(10)
      fromConsumer.sendNext(startMessage)
      send(1)
      toConsumer.expectNext(event(1))
      events.sendComplete()
      fromConsumer.sendComplete()
      results.expectError().getMessage should include("Consumer completed the event push stream")
    }

    "fail when the consumer fails" in new Setup {
      results.request(10)
      fromConsumer.sendError(new RuntimeException("rejected"))
      results.expectError().getMessage shouldBe "rejected"
      start.future.failed.futureValue
    }
  }

  "EventProducerPush" should {

    "reject a source that starts from snapshots" in {
      val source =
        EventProducerSource("TestEntity", "stream", Transformation.identity, EventProducerSettings(system))
          .withStartingFromSnapshots[String, String](identity)
      val clientSettings = GrpcClientSettings.connectToServiceAt("127.0.0.1", 0).withTls(false)

      val scalaError = intercept[IllegalArgumentException] {
        EventProducerPush[String]("origin", source, clientSettings).handler()
      }
      scalaError.getMessage should include("Stream [stream] uses starting from snapshots")

      val snapshotToEvent: java.util.function.Function[String, String] = snapshot => snapshot
      val javaSource =
        new JavaEventProducerSource("TestEntity", "stream", JavaTransformation.identity, EventProducerSettings(system))
          .withStartingFromSnapshots[String, String](snapshotToEvent)
      val javaError = intercept[IllegalArgumentException] {
        JavaEventProducerPush.create[String]("origin", javaSource, clientSettings).handler(system)
      }
      javaError.getMessage should include("Stream [stream] uses starting from snapshots")
    }

    "accept a source for Replicated Event Sourcing" in {
      val source =
        EventProducerSource("TestEntity", "stream", Transformation.identity, EventProducerSettings(system))
          .withReplicatedEventOriginFilter(new EventOriginFilter(ReplicaId("edge")))
      val clientSettings = GrpcClientSettings.connectToServiceAt("127.0.0.1", 0).withTls(false)

      // edge replication pushes the events of a replicated entity
      EventProducerPush[String]("origin", source, clientSettings).handler()
      JavaEventProducerPush
        .create[String]("origin", JavaEventProducerSource.fromScala(source), clientSettings)
        .handler(system)
    }

    "not push replicated events that the consumer replica has or gets from another replica" in {
      val source =
        EventProducerSource("TestEntity", "stream", Transformation.identity, EventProducerSettings(system))
          .withReplicatedEventOriginFilter(new EventOriginFilter(ReplicaId("edge")))
      // the cloud replica that accepts the pushed events is also connected to cloud2
      val filter = EventPusher.replicatedEventOriginFilter(
        source,
        ConsumerEventStart(replicaInfo = Some(ReplicaInfo("cloud1", Seq("cloud2")))))

      // events of the edge replica itself
      filter(replicatedEnvelope("edge")) shouldBe true
      // received from cloud1, not pushed back
      filter(replicatedEnvelope("cloud1")) shouldBe false
      // received via cloud1, which gets them directly from cloud2
      filter(replicatedEnvelope("cloud2")) shouldBe false
      // from a replica that cloud1 is not connected to
      filter(replicatedEnvelope("edge2")) shouldBe true

      // all events when it is not for Replicated Event Sourcing
      val plainSource =
        EventProducerSource("TestEntity", "stream", Transformation.identity, EventProducerSettings(system))
      EventPusher.replicatedEventOriginFilter(plainSource, ConsumerEventStart())(replicatedEnvelope("cloud1")) shouldBe
      true
    }

    "fail when only one side is for Replicated Event Sourcing" in {
      val plainSource =
        EventProducerSource("TestEntity", "stream", Transformation.identity, EventProducerSettings(system))
      val replicatedSource = plainSource.withReplicatedEventOriginFilter(new EventOriginFilter(ReplicaId("edge")))

      intercept[IllegalArgumentException] {
        EventPusher.replicatedEventOriginFilter(replicatedSource, ConsumerEventStart())
      }.getMessage should include("Stream [stream] is for Replicated Event Sourcing")

      intercept[IllegalArgumentException] {
        EventPusher.replicatedEventOriginFilter(
          plainSource,
          ConsumerEventStart(replicaInfo = Some(ReplicaInfo("cloud1", Nil))))
      }.getMessage should include("Stream [stream] is not for Replicated Event Sourcing")
    }
  }
}
