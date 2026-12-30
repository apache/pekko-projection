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

import scala.concurrent.ExecutionContext

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.grpc.producer.scaladsl.EventProducer.Transformation

import org.scalatest.wordspec.AnyWordSpecLike

object ProtobufProtocolConversionsSpec {
  final class NotSerializable
}

class ProtobufProtocolConversionsSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with LogCapturing {
  import ProtobufProtocolConversionsSpec.NotSerializable
  private implicit val ec: ExecutionContext = system.executionContext

  private val protoAnySerialization = new ProtoAnySerialization(system)
  private val pid = "TestEntity|a"
  private val offset = TimestampOffset(Instant.parse("2026-12-27T10:00:00Z"), Map(pid -> 1L))

  private def envelope(event: Option[Any], filtered: Boolean, tags: Set[String]): EventEnvelope[Any] =
    new EventEnvelope[Any](
      offset,
      pid,
      1L,
      event,
      offset.timestamp.toEpochMilli,
      eventMetadata = None,
      "TestEntity",
      slice = 5,
      filtered = filtered,
      source = "",
      tags = tags)

  private def encode(transformation: Transformation, env: EventEnvelope[Any]) =
    ProtobufProtocolConversions.transformAndEncodeEvent(transformation, env, protoAnySerialization)

  "ProtobufProtocolConversions.transformAndEncodeEvent" should {

    "encode the transformed event with its offset and tags" in {
      val transformation = Transformation.identity.registerMapper[String, String](event => Some(event.toUpperCase))
      val event = encode(transformation, envelope(Some("a"), filtered = false, Set("t1"))).futureValue.get
      protoAnySerialization.deserialize(event.payload.get) shouldBe "A"
      event.persistenceId shouldBe pid
      event.seqNr shouldBe 1L
      event.slice shouldBe 5
      event.tags shouldBe Seq("t1")
      event.offset.get.seen.map(seen => seen.persistenceId -> seen.seqNr) shouldBe Seq(pid -> 1L)
    }

    "not transform or encode an envelope that is marked as filtered" in {
      val failing = Transformation.identity.registerAsyncEnvelopeOrElseMapper(_ =>
        throw new IllegalStateException("A filtered envelope reached the transformation"))
      encode(failing, envelope(Some("a"), filtered = true, Set.empty)).futureValue shouldBe None
    }

    "return a failed future when the transformed event can't be serialized" in {
      val result = encode(Transformation.identity, envelope(Some(new NotSerializable), filtered = false, Set.empty))
      result.failed.futureValue.getMessage should include(classOf[NotSerializable].getName)
    }
  }
}
