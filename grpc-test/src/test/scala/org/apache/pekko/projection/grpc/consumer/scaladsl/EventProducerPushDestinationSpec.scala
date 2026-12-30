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

import java.util.Optional
import java.util.function.{ Function => JFunction }

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.Persistence
import pekko.persistence.query.NoOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.grpc.consumer.javadsl
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination.Transformation

import org.scalatest.wordspec.AnyWordSpecLike

class EventProducerPushDestinationSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with LogCapturing {

  private def envelope(event: Any): EventEnvelope[Any] =
    EventEnvelope(NoOffset, "Test|a", 1L, event, 0L, "Test", 1, filtered = false, source = "", tags = Set("a"))

  private val filtered: EventEnvelope[Any] =
    new EventEnvelope[Any](NoOffset, "Test|a", 1L, None, 0L, None, "Test", 1, filtered = true, source = "")

  "EventProducerPushDestination.Transformation" should {

    "pass through events without a registered transformation" in {
      val transformation = Transformation.identity.registerMapper((i: Integer) => Some(i.toString))
      transformation(envelope("event")) shouldBe envelope("event")
      transformation(filtered) shouldBe filtered
      transformation(envelope(1: Integer)).event shouldBe "1"
    }

    "apply several transformations in order" in {
      val result = Transformation.identity
        .registerTagMapper[String](env => env.tags + env.event)
        .registerMapper((s: String) => Some(s + "-1"))
        .registerEnvelopeMapper((env: EventEnvelope[String]) => Some(env.event + "-2"))
        .registerOrElsePayloadMapper(env => Some(s"${env.event}-3"))
        .registerPersistenceIdMapper(env => "Other|" + env.event)
        .apply(envelope("event"))

      result.event shouldBe "event-1-2-3"
      result.tags shouldBe Set("a", "event")
      result.persistenceId shouldBe "Other|event-1-2-3"
      result.entityType shouldBe "Other"
      result.slice shouldBe Persistence(system).sliceForPersistenceId("Other|event-1-2-3")
    }

    "not call further payload transformations for an excluded event" in {
      val result = Transformation.identity
        .registerMapper((_: String) => None)
        .registerMapper((_: String) => fail("unexpected"))
        .registerTagMapper[String](_ => fail("unexpected"))
        .registerOrElsePayloadMapper(_ => fail("unexpected"))
        .registerPersistenceIdMapper(_ => "Other|a")
        .apply(envelope("event"))

      result.eventOption shouldBe None
      result.persistenceId shouldBe "Other|a"
    }

    "be possible to define with the Java API" in {
      val excludeEmpty: JFunction[String, Optional[String]] = s => if (s.isEmpty) Optional.empty() else Optional.of(s)
      val transformation =
        javadsl.Transformation.identity
          .registerMapper(classOf[String], excludeEmpty)
          .registerTagMapper(classOf[String], (_: EventEnvelope[String]) => java.util.Set.of("b"))
          .registerPersistenceIdMapper(system, (_: EventEnvelope[Any]) => "Other|a")
          .delegate

      transformation(envelope("event")).event shouldBe "event"
      transformation(envelope("event")).tags shouldBe Set("b")
      transformation(envelope("")).eventOption shouldBe None
      transformation(filtered).persistenceId shouldBe "Other|a"
    }
  }
}
