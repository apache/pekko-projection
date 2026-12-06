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

package org.apache.pekko.projection.r2dbc.internal

import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

import org.apache.pekko
import pekko.NotUsed
import pekko.persistence.state.javadsl.DurableStateStore
import pekko.persistence.state.javadsl.GetObjectResult
import pekko.projection.BySlicesSourceProvider
import pekko.projection.internal.CanTriggerReplay
import pekko.projection.javadsl.SourceProvider
import pekko.stream.javadsl.Source
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class BySliceSourceProviderAdapterSpec extends AnyWordSpec with Matchers {

  private class Provider extends SourceProvider[Long, String] with BySlicesSourceProvider {
    override def minSlice: Int = 32
    override def maxSlice: Int = 219

    override def source(offset: Supplier[CompletionStage[Optional[Long]]]): CompletionStage[Source[String, NotUsed]] =
      CompletableFuture.completedFuture(Source.empty[String]())

    override def extractOffset(envelope: String): Long = 1L
    override def extractCreationTime(envelope: String): Long = 0L
  }

  private trait Replay extends CanTriggerReplay {
    var replayed = Option.empty[(String, Long)]

    private[pekko] override def triggerReplay(persistenceId: String, fromSeqNr: Long): Unit =
      replayed = Some(persistenceId -> fromSeqNr)
  }

  private trait Durable extends DurableStateStore[String] {
    var lookedUp = Option.empty[String]

    override def getObject(persistenceId: String): CompletionStage[GetObjectResult[String]] = {
      lookedUp = Some(persistenceId)
      CompletableFuture.completedFuture(GetObjectResult(Optional.of("stored"), 9L))
    }
  }

  "The Java by-slice source adapter" should {
    "not advertise replay or durable lookup for a plain provider" in {
      val adapted = BySliceSourceProviderAdapter(new Provider)
      adapted.isInstanceOf[CanTriggerReplay] shouldBe false
      adapted.isInstanceOf[DurableStateStore[?]] shouldBe false
    }

    "forward only replay when the provider supports only replay" in {
      val provider = new Provider with Replay
      val adapted = BySliceSourceProviderAdapter(provider)
      adapted.isInstanceOf[CanTriggerReplay] shouldBe true
      adapted.isInstanceOf[DurableStateStore[?]] shouldBe false
      adapted.minSlice shouldBe 32
      adapted.maxSlice shouldBe 219
      adapted.asInstanceOf[CanTriggerReplay].triggerReplay("replay-only", 5L)
      provider.replayed shouldBe Some("replay-only" -> 5L)
    }

    "forward only durable lookup when the provider supports only durable lookup" in {
      val provider = new Provider with Durable
      val adapted = BySliceSourceProviderAdapter(provider)
      adapted.isInstanceOf[CanTriggerReplay] shouldBe false
      adapted.isInstanceOf[DurableStateStore[?]] shouldBe true
      assertDurableLookup(adapted, provider, "durable-only")
    }

    "forward both replay and durable lookup when the provider supports both" in {
      val provider = new Provider with Replay with Durable
      val adapted = BySliceSourceProviderAdapter(provider)
      adapted.isInstanceOf[CanTriggerReplay] shouldBe true
      adapted.isInstanceOf[DurableStateStore[?]] shouldBe true
      adapted.asInstanceOf[CanTriggerReplay].triggerReplay("dual", 8L)
      provider.replayed shouldBe Some("dual" -> 8L)
      assertDurableLookup(adapted, provider, "dual")
    }
  }

  private def assertDurableLookup(adapted: AnyRef, provider: Durable, persistenceId: String): Unit = {
    val result = adapted.asInstanceOf[DurableStateStore[String]].getObject(persistenceId)
      .toCompletableFuture
      .get(3, TimeUnit.SECONDS)
    provider.lookedUp shouldBe Some(persistenceId)
    result.value shouldBe Optional.of("stored")
    result.revision shouldBe 9L
  }
}
