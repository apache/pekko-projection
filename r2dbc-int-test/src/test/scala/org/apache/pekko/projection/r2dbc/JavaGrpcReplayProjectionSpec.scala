/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.pekko.projection.r2dbc

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Collections
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.jdk.FutureConverters._

import com.google.protobuf.timestamp.Timestamp

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.grpc.GrpcClientSettings
import pekko.http.scaladsl.Http
import pekko.persistence.query.Offset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.typed.PersistenceId
import pekko.projection.HandlerRecoveryStrategy
import pekko.projection.ProjectionId
import pekko.projection.TestStatusObserver
import pekko.projection.eventsourced.javadsl.EventSourcedProvider
import pekko.projection.grpc.consumer.GrpcQuerySettings
import pekko.projection.grpc.consumer.javadsl.GrpcReadJournal
import pekko.projection.grpc.internal.ProtoAnySerialization
import pekko.projection.grpc.internal.proto
import pekko.projection.internal.CanTriggerReplay
import pekko.stream.QueueOfferResult
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

class JavaGrpcReplayProjectionSpec
    extends ScalaTestWithActorTestKit(
      ConfigFactory.parseString("pekko.http.server.enable-http2 = on").withFallback(TestConfig.config))
    with AnyWordSpecLike
    with TestDbLifecycle
    with LogCapturing {

  override def typedSystem: ActorSystem[?] = system

  "A Java R2DBC projection consuming over gRPC" should {
    "request a missing sequence over HTTP/2 and durably checkpoint the replay" in {
      if (r2dbcProjectionSettings.dialect != Dialect.Postgres)
        cancel("This regression checks the PostgreSQL checkpoint directly.")

      val streamId = "java-replay-" + UUID.randomUUID()
      val projectionId = ProjectionId(streamId, "0-1023")
      val pid = PersistenceId("JavaReplayTest", "only").id
      val slice = persistenceExt.sliceForPersistenceId(pid)
      val start = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(10L)
      def timestamp(seqNr: Long) = start.plusMillis(seqNr)
      val init = createTestProbe[proto.InitReq]()
      val replayOrFailure = createTestProbe[Either[Throwable, proto.ReplayReq]]()
      val handled = createTestProbe[(Long, String)]()
      val status = createTestProbe[TestStatusObserver.Status]()
      val producerSerialization = new ProtoAnySerialization(system, Nil, ProtoAnySerialization.Prefer.Java)

      // The remote producer is a fixture. The Java consumer, transport, replay decision and offset write are real.
      val (queue, fromProducer) =
        Source.queue[proto.StreamOut](8).preMaterialize()
      val service = new proto.EventProducerService {
        override def eventsBySlices(in: Source[proto.StreamIn, NotUsed]): Source[proto.StreamOut, NotUsed] =
          in.via(Flow.fromSinkAndSourceCoupled(
            Sink.foreach[proto.StreamIn] { req =>
              req.message match {
                case proto.StreamIn.Message.Init(value)   => init.ref ! value
                case proto.StreamIn.Message.Replay(value) => replayOrFailure.ref ! Right(value)
                case _                                    =>
              }
            },
            fromProducer))

        override def eventTimestamp(in: proto.EventTimestampRequest): Future[proto.EventTimestampResponse] =
          Future.failed(new AssertionError("The test seeds the previous sequence in the projection's own offset store"))

        override def loadEvent(in: proto.LoadEventRequest): Future[proto.LoadEventResponse] =
          Future.failed(new AssertionError("The missing sequence must come from the requested gRPC stream replay"))
      }

      def send(seqNr: Long, payload: Option[String], source: String = ""): Unit = {
        val seen = Seq(proto.PersistenceIdSeqNr(pid, seqNr))
        val offset = proto.Offset(Some(Timestamp(timestamp(seqNr))), seen)
        val event = proto.Event(
          persistenceId = pid,
          seqNr = seqNr,
          slice = slice,
          offset = Some(offset),
          payload = payload.map(producerSerialization.serialize),
          source = source)
        queue.offer(proto.StreamOut(proto.StreamOut.Message.Event(event))) shouldBe
        QueueOfferResult.Enqueued
      }

      def storedCheckpoint(): Option[(Long, Instant)] = {
        val table = r2dbcProjectionSettings.timestampOffsetTableWithSchema
        r2dbcExecutor.selectOne("read the actually committed projection checkpoint")(
          _.createStatement(
            s"""SELECT seq_nr, timestamp_offset FROM $table
               |WHERE projection_name = $$1 AND projection_key = $$2 AND persistence_id = $$3
               |ORDER BY seq_nr DESC LIMIT 1""".stripMargin)
            .bind(0, projectionId.name)
            .bind(1, projectionId.key)
            .bind(2, pid),
          row => row.get("seq_nr", classOf[java.lang.Long]).longValue -> row.get("timestamp_offset", classOf[Instant]))
          .futureValue
      }

      val binding = Http().newServerAt("127.0.0.1", 0).bind(proto.EventProducerServiceHandler(service)).futureValue
      try {
        val journal = GrpcReadJournal.create(
          system,
          GrpcQuerySettings.create(streamId),
          GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort).withTls(false),
          Collections.emptyList())
        try {
          val provider = EventSourcedProvider.eventsBySlices[String](system, journal, streamId, 0, 1023)
          provider.isInstanceOf[CanTriggerReplay] shouldBe true
          val observer = new TestStatusObserver[EventEnvelope[String]](status.ref) {
            override def failed(id: ProjectionId, cause: Throwable): Unit =
              replayOrFailure.ref ! Left(cause)
          }
          val backoff = java.time.Duration.ofMillis(20L)
          val running = javadsl.R2dbcProjection.exactlyOnce[Offset, EventEnvelope[String]](
            projectionId,
            Optional.of(r2dbcProjectionSettings),
            provider,
            () =>
              new javadsl.R2dbcHandler[EventEnvelope[String]] {
                override def process(session: javadsl.R2dbcSession, envelope: EventEnvelope[String])
                    : CompletionStage[Done] = {
                  handled.ref ! ((envelope.sequenceNr, envelope.event))
                  CompletableFuture.completedFuture(Done)
                }
              },
            system)
            .withRecoveryStrategy(HandlerRecoveryStrategy.fail)
            .withRestartBackoff(backoff, backoff, 0.0, 0)
            .withStatusObserver(observer)
            .run()

          try {
            init.expectMessageType[proto.InitReq].streamId shouldBe streamId
            send(1L, Some("first"))
            handled.expectMessage(1L -> "first")
            eventually {
              storedCheckpoint() shouldBe Some(1L -> timestamp(1L))
            }

            // The original delivery lacks sequence 2. It cannot legally advance this projection's checkpoint.
            send(3L, None, "BT")
            replayOrFailure.expectMessage(Right(proto.ReplayReq(Seq(proto.PersistenceIdSeqNr(pid, 2L)))))
            storedCheckpoint() shouldBe Some(1L -> timestamp(1L))

            send(2L, Some("missing"))
            send(3L, Some("after replay"))
            handled.expectMessage(2L -> "missing")
            handled.expectMessage(3L -> "after replay")
            eventually {
              storedCheckpoint() shouldBe Some(3L -> timestamp(3L))
            }
          } finally {
            val _ = Await.ready(running.stop(), 10.seconds)
          }
        } finally {
          val _ = Await.ready(journal.close().asScala, 10.seconds)
        }
      } finally {
        // Closing the journal cancels the response stream, which completes the queue asynchronously. Completing a
        // queue that is already completed throws, and that would replace the result of the test.
        try queue.complete()
        catch {
          case _: IllegalStateException =>
        }
        val _ = Await.ready(binding.terminate(3.seconds), 10.seconds)
      }
    }
  }
}
