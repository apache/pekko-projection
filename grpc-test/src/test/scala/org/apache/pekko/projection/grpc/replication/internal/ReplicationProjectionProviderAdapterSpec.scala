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

package org.apache.pekko.projection.grpc.replication.internal

import java.time.Instant

import scala.concurrent.Future
import scala.util.control.NoStackTrace

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.EventTimestampQuery
import pekko.persistence.query.typed.scaladsl.LoadEventQuery
import pekko.projection.BySlicesSourceProvider
import pekko.projection.ProjectionContext
import pekko.projection.ProjectionId
import pekko.projection.internal.CanTriggerReplay
import pekko.projection.javadsl.{ SourceProvider => JSourceProvider }
import pekko.projection.r2dbc.internal.BySliceSourceProviderAdapter
import pekko.projection.scaladsl.SourceProvider
import pekko.stream.scaladsl.FlowWithContext
import pekko.stream.scaladsl.Source

import org.scalatest.wordspec.AnyWordSpecLike

object ReplicationProjectionProviderAdapterSpec {
  private type Envelope = EventEnvelope[AnyRef]

  private final class Captured(val provider: JSourceProvider[Offset, Envelope])
      extends RuntimeException("captured")
      with NoStackTrace

  private class PlainProvider extends SourceProvider[Offset, Envelope] with BySlicesSourceProvider {
    override def minSlice: Int = 32
    override def maxSlice: Int = 219
    override def source(offset: () => Future[Option[Offset]]): Future[Source[Envelope, NotUsed]] =
      Future.successful(Source.empty)
    override def extractOffset(envelope: Envelope): Offset = envelope.offset
    override def extractCreationTime(envelope: Envelope): Long = envelope.timestamp
  }

  private trait Queries extends EventTimestampQuery with LoadEventQuery {
    override def timestampOf(persistenceId: String, sequenceNr: Long): Future[Option[Instant]] =
      Future.successful(if (persistenceId == "known") Some(Instant.ofEpochMilli(sequenceNr)) else None)

    override def loadEnvelope[Event](persistenceId: String, sequenceNr: Long): Future[EventEnvelope[Event]] =
      Future.successful(
        new EventEnvelope[Event](NoOffset, persistenceId, sequenceNr, None, 0L, None, "entity", 32))
  }

  private trait Replay extends CanTriggerReplay {
    var replayed = Option.empty[(String, Long)]
    private[pekko] override def triggerReplay(persistenceId: String, fromSeqNr: Long): Unit =
      replayed = Some(persistenceId -> fromSeqNr)
  }
}

class ReplicationProjectionProviderAdapterSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike {
  import ReplicationProjectionProviderAdapterSpec._

  // The provider as seen by the R2DBC projection that a Java ReplicationProjectionProvider creates.
  private def throughJavaReplication(provider: SourceProvider[Offset, Envelope]) = {
    val adapted = ReplicationProjectionProviderAdapter.toScala((_, javaProvider, _, _) =>
      throw new Captured(javaProvider))
    val captured = intercept[Captured] {
      adapted(
        ProjectionId("replication", "32-219"),
        provider,
        FlowWithContext[Envelope, ProjectionContext].map(_ => Done),
        system)
    }
    BySliceSourceProviderAdapter(captured.provider)
  }

  "The Java replication projection provider adapter" should {
    "preserve replay, timestamp lookup and event loading" in {
      val provider = new PlainProvider with Queries with Replay
      val adapted = throughJavaReplication(provider)

      adapted.minSlice shouldBe 32
      adapted.maxSlice shouldBe 219
      adapted match {
        case replay: CanTriggerReplay => replay.triggerReplay("pid", 5L)
        case other                    => fail(s"[$other] does not support replay")
      }
      provider.replayed shouldBe Some("pid" -> 5L)

      adapted.timestampOf("known", 7L).futureValue shouldBe Some(Instant.ofEpochMilli(7L))
      adapted.timestampOf("unknown", 7L).futureValue shouldBe None
      val loaded = adapted.loadEnvelope[AnyRef]("pid", 9L).futureValue
      loaded.persistenceId shouldBe "pid"
      loaded.sequenceNr shouldBe 9L
    }

    "not advertise replay, and fail lookups, when the provider does not support them" in {
      val adapted = throughJavaReplication(new PlainProvider)

      adapted.isInstanceOf[CanTriggerReplay] shouldBe false
      adapted.timestampOf("pid", 1L).failed.futureValue shouldBe an[IllegalArgumentException]
      adapted.loadEnvelope[AnyRef]("pid", 1L).failed.futureValue shouldBe an[IllegalArgumentException]
    }
  }
}
