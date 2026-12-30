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
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.grpc.GrpcClientSettings
import pekko.http.scaladsl.Http
import pekko.persistence.query.NoOffset
import pekko.projection.grpc.consumer.GrpcQuerySettings
import pekko.projection.grpc.internal.ProtoAnySerialization
import pekko.projection.grpc.internal.proto
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

class GrpcReadJournalReplicaInfoSpec
    extends ScalaTestWithActorTestKit(ConfigFactory.parseString("pekko.http.server.enable-http2 = on"))
    with AnyWordSpecLike
    with LogCapturing {

  "GrpcReadJournal" should {
    "send the replica info when starting a stream and when loading an event" in {
      val streamId = "replica-info"
      val requests = createTestProbe[Option[proto.ReplicaInfo]]()
      val service = new proto.EventProducerService {
        override def eventsBySlices(in: Source[proto.StreamIn, NotUsed]): Source[proto.StreamOut, NotUsed] =
          in.take(1).mapConcat { request =>
            requests.ref ! request.getInit.replicaInfo
            Nil
          }

        override def eventTimestamp(in: proto.EventTimestampRequest): Future[proto.EventTimestampResponse] =
          Future.failed(new UnsupportedOperationException)

        override def loadEvent(in: proto.LoadEventRequest): Future[proto.LoadEventResponse] = {
          requests.ref ! in.replicaInfo
          Future.failed(new UnsupportedOperationException)
        }
      }
      val binding = Http().newServerAt("127.0.0.1", 0).bind(proto.EventProducerServiceHandler(service)).futureValue
      val replicaInfo = proto.ReplicaInfo("replica2", Seq("replica1", "replica3"))
      val journal = GrpcReadJournal(
        GrpcQuerySettings(streamId),
        GrpcClientSettings.connectToServiceAt("127.0.0.1", binding.localAddress.getPort).withTls(false),
        protobufDescriptors = Nil,
        ProtoAnySerialization.Prefer.Scala,
        Some(replicaInfo))
      try {
        journal.eventsBySlices[String](streamId, 0, 1023, NoOffset).runWith(Sink.ignore)
        requests.expectMessage(Some(replicaInfo))

        journal.loadEnvelope[String]("entity|pid", 1L).failed.futureValue
        requests.expectMessage(Some(replicaInfo))
      } finally {
        try journal.close().futureValue
        finally binding.terminate(3.seconds).futureValue
      }
    }
  }
}
