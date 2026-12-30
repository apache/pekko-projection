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

package org.apache.pekko.projection.grpc.consumer.scaladsl

import scala.concurrent.Future
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.grpc.GrpcClientSettings
import pekko.http.scaladsl.Http
import pekko.persistence.query.NoOffset
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.consumer.GrpcQuerySettings
import pekko.projection.grpc.internal.proto
import pekko.stream.KillSwitches
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

class GrpcReadJournalFilterInitializationSpec
    extends ScalaTestWithActorTestKit(ConfigFactory.parseString("pekko.http.server.enable-http2 = on"))
    with AnyWordSpecLike
    with LogCapturing {

  private class RecordingEventProducerService(initialRequests: ActorRef[proto.StreamIn],
      updates: ActorRef[proto.StreamIn])
      extends proto.EventProducerService {
    override def eventsBySlices(in: Source[proto.StreamIn, NotUsed]): Source[proto.StreamOut, NotUsed] =
      in.zipWithIndex.mapConcat {
        case (request, 0L) =>
          initialRequests ! request
          Nil
        case (request, _) =>
          updates ! request
          Nil
      }

    override def eventTimestamp(in: proto.EventTimestampRequest): Future[proto.EventTimestampResponse] =
      Future.failed(new UnsupportedOperationException)

    override def loadEvent(in: proto.LoadEventRequest): Future[proto.LoadEventResponse] =
      Future.failed(new UnsupportedOperationException)
  }

  "GrpcReadJournal" should {
    "send the current filter in the first request each time a source is materialized" in {
      val streamId = "reusable-source"
      val initialRequests = createTestProbe[proto.StreamIn]()
      val updates = createTestProbe[proto.StreamIn]()
      val handler =
        proto.EventProducerServiceHandler(new RecordingEventProducerService(initialRequests.ref, updates.ref))
      val binding = Http().newServerAt("127.0.0.1", 0).bind(handler).futureValue
      val journal = GrpcReadJournal(
        GrpcQuerySettings(streamId),
        GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort).withTls(false),
        protobufDescriptors = Nil)

      val killSwitch = KillSwitches.shared("reusable-source")
      try {
        val registry = ConsumerFilter(system).ref
        val filterProbe = createTestProbe[ConsumerFilter.CurrentFilter]()
        // Construct the source before the first update: no filter should be cached here.
        val source = journal.eventsBySlices[String](streamId, 0, 1023, NoOffset)
        val before = ConsumerFilter.ExcludeTags(Set("before"))
        registry ! ConsumerFilter.UpdateFilter(streamId, Seq(before))
        registry ! ConsumerFilter.GetFilter(streamId, filterProbe.ref)
        filterProbe.expectMessage(ConsumerFilter.CurrentFilter(streamId, Seq(before)))

        def expectInit(tag: String): Unit = {
          val criterion = proto.FilterCriteria(proto.FilterCriteria.Message.ExcludeTags(proto.ExcludeTags(Seq(tag))))
          val init = proto.InitReq(streamId, sliceMin = 0, sliceMax = 1023, offset = None, filter = Seq(criterion))
          initialRequests.expectMessage(proto.StreamIn(proto.StreamIn.Message.Init(init)))
        }

        val firstRun = source.via(killSwitch.flow).runWith(Sink.ignore)
        expectInit("before")

        val after = ConsumerFilter.ExcludeTags(Set("after"))
        registry ! ConsumerFilter.UpdateFilter(streamId, Seq(ConsumerFilter.RemoveExcludeTags(Set("before")), after))
        registry ! ConsumerFilter.GetFilter(streamId, filterProbe.ref)
        filterProbe.expectMessage(ConsumerFilter.CurrentFilter(streamId, Seq(after)))

        // Before opening the second call, the active one must still receive its live diff.
        updates.receiveMessage().getFilter.criteria should contain theSameElementsAs Seq(
          proto.FilterCriteria(proto.FilterCriteria.Message.RemoveExcludeTags(proto.RemoveExcludeTags(Seq("before")))),
          proto.FilterCriteria(proto.FilterCriteria.Message.ExcludeTags(proto.ExcludeTags(Seq("after")))))

        val secondRun = source.via(killSwitch.flow).runWith(Sink.ignore)
        expectInit("after")

        killSwitch.shutdown()
        firstRun.futureValue shouldBe Done
        secondRun.futureValue shouldBe Done
      } finally {
        killSwitch.shutdown()
        try journal.close().futureValue
        finally binding.terminate(3.seconds).futureValue
      }
    }

    "send the initial consumer filter from the settings in the first request" in {
      val streamId = "initial-filter"
      val initialRequests = createTestProbe[proto.StreamIn]()
      val updates = createTestProbe[proto.StreamIn]()
      val handler =
        proto.EventProducerServiceHandler(new RecordingEventProducerService(initialRequests.ref, updates.ref))
      val binding = Http().newServerAt("127.0.0.1", 0).bind(handler).futureValue
      val journal = GrpcReadJournal(
        GrpcQuerySettings(streamId).withInitialConsumerFilter(Vector(ConsumerFilter.ExcludeTags(Set("initial")))),
        GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort).withTls(false),
        protobufDescriptors = Nil)

      val killSwitch = KillSwitches.shared("initial-filter")
      try {
        val source = journal.eventsBySlices[String](streamId, 0, 1023, NoOffset)
        // the filter remains when the stream is restarted
        (1 to 2).foreach { _ =>
          val (streamKillSwitch, done) =
            source.viaMat(KillSwitches.single)(Keep.right).via(killSwitch.flow).toMat(Sink.ignore)(Keep.both).run()
          initialRequests.receiveMessage().getInit.filter shouldBe Seq(
            proto.FilterCriteria(proto.FilterCriteria.Message.ExcludeTags(proto.ExcludeTags(Seq("initial")))))
          streamKillSwitch.shutdown()
          done.futureValue shouldBe Done
        }
      } finally {
        killSwitch.shutdown()
        try journal.close().futureValue
        finally binding.terminate(3.seconds).futureValue
      }
    }
  }
}
