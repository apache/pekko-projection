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

package org.apache.pekko.projection.eventsourced.scaldsl

import java.time.Instant
import java.util.Optional
import java.util.concurrent.CompletableFuture

import scala.concurrent.Future
import scala.jdk.FutureConverters._
import com.typesafe.config.ConfigFactory
import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.persistence.Persistence
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.Sequence
import pekko.persistence.query.typed.{ EventEnvelope => TypedEnvelope }
import pekko.persistence.query.typed.{ javadsl => JQueries }
import pekko.persistence.query.scaladsl.EventsByTagQuery
import pekko.persistence.query.typed.scaladsl.EventTimestampQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceStartingFromSnapshotsQuery
import pekko.persistence.query.typed.scaladsl.LoadEventQuery
import pekko.persistence.testkit.PersistenceTestKitPlugin
import pekko.persistence.testkit.query.scaladsl.PersistenceTestKitReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.scaladsl.Effect
import pekko.persistence.typed.scaladsl.EventSourcedBehavior
import pekko.projection.BySlicesSourceProvider
import pekko.projection.eventsourced.javadsl.{ EventSourcedProvider => JProvider }
import pekko.projection.eventsourced.scaladsl.EventSourcedProvider
import pekko.projection.internal.CanTriggerReplay
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.scaladsl.TestSink
import org.scalatest.Inspectors.forEvery
import org.scalatest.freespec.AnyFreeSpecLike

object EventSourcedProviderSpec {
  private val config = PersistenceTestKitPlugin.config.withFallback(
    ConfigFactory.parseString("""
    pekko.loglevel = DEBUG
    pekko.persistence.testkit.events.serialize = off
      """))

  private case class Command(event: String, ack: ActorRef[Done])
  private case class State()

  private def testBehaviour(persistenceId: String, tags: Set[String], maybeJournal: Option[String]) = {
    val behavior = EventSourcedBehavior[Command, String, State](
      PersistenceId.ofUniqueId(persistenceId),
      State(),
      (_, command) =>
        Effect.persist(command.event).thenRun { _ =>
          command.ack ! Done
        },
      (state, _) => state)
      .withTagger(_ => tags)
    maybeJournal.fold(
      behavior
    )(journal =>
      behavior
        .withJournalPluginId(s"$journal.journal")
        .withJournalPluginConfig(Some(journalConfig(journal))))
  }

  private def journalConfig(journal: String) = {
    ConfigFactory.parseString(s"""
      $journal {
        journal.class = "${classOf[PersistenceTestKitPlugin].getName}"
        query = $${pekko.persistence.testkit.query}
      }
    """).withFallback(ConfigFactory.load()).resolve()
  }

  private val entityType = "Test"
  private def makeFullPersistenceId(persistenceId: String) = {
    s"$entityType|$persistenceId"
  }
}

class EventSourcedProviderSpec
    extends ScalaTestWithActorTestKit(EventSourcedProviderSpec.config)
    with LogCapturing
    with AnyFreeSpecLike {
  import EventSourcedProviderSpec._

  implicit private val classic: pekko.actor.ActorSystem = system.classicSystem
  private lazy val persistence = Persistence(system)
  private lazy val numberOfSlices = persistence.numberOfSlices

  private def setup(persistenceId: String, tags: Set[String] = Set.empty, maybeJournal: Option[String] = None) = {
    val probe = createTestProbe[Done]()
    val ref = spawn(testBehaviour(persistenceId, tags, maybeJournal))
    def makeEvent(event: String) = {
      Seq(Some(s"$persistenceId-$event"), maybeJournal).flatten.mkString("-")
    }
    ref ! Command(makeEvent("event-1"), probe.ref)
    probe.expectMessage(Done)
    ref ! Command(makeEvent("event-2"), probe.ref)
    probe.expectMessage(Done)
    ref ! Command(makeEvent("event-3"), probe.ref)
    probe.expectMessage(Done)
  }

  private def assertTag(tag: String, expectedEvents: Seq[String], maybeJournal: Option[String] = None) = {
    maybeJournal
      .fold(
        EventSourcedProvider
          .eventsByTag[String](
            system,
            PersistenceTestKitReadJournal.Identifier,
            tag
          )
      )(journal =>
        EventSourcedProvider
          .eventsByTag[String](
            system,
            s"$journal.query",
            journalConfig(journal),
            tag
          ))
      .source(() => Future.successful(Some(NoOffset)))
      .futureValue
      .map(_.event)
      .runWith(TestSink())
      .request(expectedEvents.size)
      .expectNextN(expectedEvents)
      .request(1)
      .expectNoMessage()
  }

  private def assertSlices(minSlice: Int, maxSlice: Int, expectedEvents: Seq[String],
      maybeJournal: Option[String] = None) = {
    maybeJournal
      .fold(
        EventSourcedProvider
          .eventsBySlices[String](
            system,
            PersistenceTestKitReadJournal.Identifier,
            entityType,
            minSlice,
            maxSlice
          )
      )(journal =>
        EventSourcedProvider
          .eventsBySlices[String](
            system,
            s"$journal.query",
            journalConfig(journal),
            entityType,
            minSlice,
            maxSlice
          ))
      .source(() => Future.successful(Some(NoOffset)))
      .futureValue
      .map(_.event)
      .runWith(TestSink())
      .request(expectedEvents.size)
      .expectNextN(expectedEvents)
      .request(1)
      .expectNoMessage()
  }

  "Should " - {
    "provide snapshot-backed slices" - {
      "forward the stored checkpoint, snapshot transformation and optional replay" in {
        val calls = createTestProbe[(String, Int, Int, Offset)]()
        val replays = createTestProbe[(String, Long)]()
        val loaded = TypedEnvelope(Sequence(105L), "Cart|1", 6L, "event-6", 1300L, "Cart", 11)
        val query = new EventsBySliceStartingFromSnapshotsQuery with EventTimestampQuery with LoadEventQuery
          with CanTriggerReplay {
          override def eventsBySlicesStartingFromSnapshots[S, E](
              entityType: String, minSlice: Int, maxSlice: Int, offset: Offset, transformSnapshot: S => E) = {
            calls.ref ! ((entityType, minSlice, maxSlice, offset))
            Source.single(TypedEnvelope(Sequence(100L), "Cart|1", 5L, transformSnapshot(17.asInstanceOf[S]),
              1234L, entityType, 11, filtered = false, source = "snapshot"))
          }
          override def sliceForPersistenceId(persistenceId: String): Int = fail("unexpected slice lookup")
          override def sliceRanges(numberOfRanges: Int): Seq[Range] = fail("unexpected range lookup")
          override def timestampOf(persistenceId: String, sequenceNr: Long): Future[Option[Instant]] =
            Future.successful(
              if ((persistenceId, sequenceNr) == ("Cart|1", 6L)) Some(Instant.ofEpochMilli(1300L)) else None)
          override def loadEnvelope[E](persistenceId: String, sequenceNr: Long): Future[TypedEnvelope[E]] =
            if ((persistenceId, sequenceNr) == ("Cart|1", 6L)) Future.successful(loaded.asInstanceOf[TypedEnvelope[E]])
            else Future.failed(new NoSuchElementException(persistenceId))
          override private[pekko] def triggerReplay(persistenceId: String, fromSeqNr: Long): Unit =
            replays.ref ! ((persistenceId, fromSeqNr))
        }
        val provider = EventSourcedProvider.eventsBySlicesStartingFromSnapshots[Int, String](
          system, query, "Cart", 10, 12)(amount => s"balance=$amount")

        val slices = provider.asInstanceOf[BySlicesSourceProvider]
        (slices.minSlice, slices.maxSlice) shouldBe (10, 12)
        provider.asInstanceOf[CanTriggerReplay].triggerReplay("Cart|1", 6L)
        replays.expectMessage(("Cart|1", 6L))

        provider.asInstanceOf[EventTimestampQuery].timestampOf("Cart|1", 6L).futureValue shouldBe
        Some(Instant.ofEpochMilli(1300L))
        (provider.asInstanceOf[LoadEventQuery].loadEnvelope[String]("Cart|1", 6L).futureValue eq loaded) shouldBe true

        val failure = new IllegalStateException("offset unavailable")
        (provider.source(() => Future.failed(failure)).failed.futureValue eq failure) shouldBe true
        val envelope = provider.source(() => Future.successful(Some(Sequence(90L)))).futureValue
          .runWith(pekko.stream.scaladsl.Sink.head).futureValue
        calls.expectMessage(("Cart", 10, 12, Sequence(90L)))
        envelope.event shouldBe "balance=17"
        envelope.persistenceId shouldBe "Cart|1"
        envelope.sequenceNr shouldBe 5L
        envelope.source shouldBe "snapshot"
        provider.extractOffset(envelope) shouldBe Sequence(100L)
        provider.extractCreationTime(envelope) shouldBe 1234L
      }

      "use NoOffset for a new Java projection without advertising unsupported replay" in {
        val calls = createTestProbe[(String, Int, Int, Offset)]()
        val query = new JQueries.EventsBySliceStartingFromSnapshotsQuery {
          override def eventsBySlicesStartingFromSnapshots[S, E](
              entityType: String, minSlice: Int, maxSlice: Int, offset: Offset,
              transformSnapshot: java.util.function.Function[S, E]) = {
            calls.ref ! ((entityType, minSlice, maxSlice, offset))
            Source.single(TypedEnvelope(Sequence(50L), "Cart|2", 3L, transformSnapshot.apply("stored".asInstanceOf[S]),
              9876L, entityType, 1)).asJava
          }
          override def sliceForPersistenceId(persistenceId: String): Int = fail("unexpected slice lookup")
          override def sliceRanges(numberOfRanges: Int): java.util.List[pekko.japi.Pair[Integer, Integer]] =
            fail("unexpected range lookup")
        }
        val load: java.util.function.Function[String, String] = value => s"loaded:$value"
        val provider = JProvider.eventsBySlicesStartingFromSnapshots[String, String](system, query, "Cart", 1, 2, load)

        provider.isInstanceOf[CanTriggerReplay] shouldBe false
        val envelope = provider.source(() => CompletableFuture.completedFuture(Optional.empty[Offset]()))
          .asScala.futureValue.asScala.runWith(pekko.stream.scaladsl.Sink.head).futureValue
        calls.expectMessage(("Cart", 1, 2, NoOffset))
        envelope.event shouldBe "loaded:stored"
        provider.extractOffset(envelope) shouldBe Sequence(50L)
        provider.extractCreationTime(envelope) shouldBe 9876L

        // A function declared for a supertype of the snapshot and a subtype of the event is accepted.
        val pretyped: java.util.function.Function[AnyRef, String] = value => s"pretyped:$value"
        val widened =
          JProvider.eventsBySlicesStartingFromSnapshots[String, CharSequence](system, query, "Cart", 1, 2, pretyped)
        val widenedEnvelope = widened.source(() => CompletableFuture.completedFuture(Optional.empty[Offset]()))
          .asScala.futureValue.asScala.runWith(pekko.stream.scaladsl.Sink.head).futureValue
        calls.expectMessage(("Cart", 1, 2, NoOffset))
        widenedEnvelope.event shouldBe "pretyped:stored"
      }
    }

    "provide different events" - {
      "by tags" - {
        "for different tags" in {
          val persistenceId1 = "a-id-1"
          val persistenceId2 = "a-id-2"
          val tag1 = "a-tag-1"
          val tag2 = "a-tag-2"

          setup(persistenceId1, Set(tag1))
          setup(persistenceId2, Set(tag2))

          assertTag(tag1, Seq(s"$persistenceId1-event-1", s"$persistenceId1-event-2", s"$persistenceId1-event-3"))
          assertTag(tag2, Seq(s"$persistenceId2-event-1", s"$persistenceId2-event-2", s"$persistenceId2-event-3"))
        }

        "for different journals" in {
          val persistenceId1 = "b-id-1"
          val tag1 = "b-tag-1"
          val journal1 = "b-journal-1"
          val journal2 = "b-journal-2"

          setup(persistenceId1, Set(tag1), Some(journal1))
          setup(persistenceId1, Set(tag1), Some(journal2))

          val expectedEvents = Seq(s"$persistenceId1-event-1", s"$persistenceId1-event-2", s"$persistenceId1-event-3")
          assertTag(tag1, expectedEvents.map(_ + s"-$journal1"), Some(journal1))
          assertTag(tag1, expectedEvents.map(_ + s"-$journal2"), Some(journal2))
        }

        "using direct query instance" in {
          val persistenceId = "e-id-1"
          val tag = "e-tag-1"
          val journal = "e-journal-1"

          // Write events to a custom journal — if the implementation ignores the
          // passed query instance and reads from the default journal instead,
          // these events will not be found and the test will fail
          setup(persistenceId, Set(tag), Some(journal))

          val eventsByTagQuery =
            PersistenceQuery(system).readJournalFor[EventsByTagQuery](s"$journal.query", journalConfig(journal))
          EventSourcedProvider
            .eventsByTag[String](system, eventsByTagQuery, tag)
            .source(() => Future.successful(Some(NoOffset)))
            .futureValue
            .map(_.event)
            .runWith(TestSink())
            .request(3)
            .expectNextN(
              Seq(s"$persistenceId-event-1-$journal", s"$persistenceId-event-2-$journal",
                s"$persistenceId-event-3-$journal"))
            .request(1)
            .expectNoMessage()
        }
      }

      "by slices" - {
        "for different slices" in {
          val persistenceId1 = makeFullPersistenceId("c-id-1")
          val persistenceId2 = makeFullPersistenceId("c-id-2")

          val slice1 = persistence.sliceForPersistenceId(persistenceId1)
          val slice2 = persistence.sliceForPersistenceId(persistenceId2)
          slice1 should not be slice2

          setup(persistenceId1)
          setup(persistenceId2)

          val expectedEvents1 = Seq(s"$persistenceId1-event-1", s"$persistenceId1-event-2", s"$persistenceId1-event-3")
          val expectedEvents2 = Seq(s"$persistenceId2-event-1", s"$persistenceId2-event-2", s"$persistenceId2-event-3")
          assertSlices(0, numberOfSlices - 1, expectedEvents1 ++ expectedEvents2)
          assertSlices(slice1, slice1, expectedEvents1)
          assertSlices(slice2, slice2, expectedEvents2)
        }

        "for different journals" in {
          val persistenceId1 = makeFullPersistenceId("d-id-1")
          val journal1 = "d-journal-1"
          val journal2 = "d-journal-2"

          setup(persistenceId1, maybeJournal = Some(journal1))
          setup(persistenceId1, maybeJournal = Some(journal2))

          val expectedEvents = Seq(s"$persistenceId1-event-1", s"$persistenceId1-event-2", s"$persistenceId1-event-3")
          assertSlices(0, numberOfSlices - 1, expectedEvents.map(_ + s"-$journal1"), maybeJournal = Some(journal1))
          assertSlices(0, numberOfSlices - 1, expectedEvents.map(_ + s"-$journal2"), maybeJournal = Some(journal2))
        }

        "using direct query instance" in {
          val persistenceId = makeFullPersistenceId("f-id-1")
          val journal = "f-journal-1"
          val slice = persistence.sliceForPersistenceId(persistenceId)

          // Write events to a custom journal — if the implementation ignores the
          // passed query instance and reads from the default journal instead,
          // these events will not be found and the test will fail
          setup(persistenceId, maybeJournal = Some(journal))

          val eventsBySlicesQuery =
            PersistenceQuery(system).readJournalFor[EventsBySliceQuery](s"$journal.query", journalConfig(journal))
          EventSourcedProvider
            .eventsBySlices[String](system, eventsBySlicesQuery, entityType, slice, slice)
            .source(() => Future.successful(Some(NoOffset)))
            .futureValue
            .map(_.event)
            .runWith(TestSink())
            .request(3)
            .expectNextN(
              Seq(s"$persistenceId-event-1-$journal", s"$persistenceId-event-2-$journal",
                s"$persistenceId-event-3-$journal"))
            .request(1)
            .expectNoMessage()
        }
      }
    }

    "for different journals" - {
      val persistenceId1 = makeFullPersistenceId("d-id-1")
      val journal1 = "d-journal-1"
      val journal2 = "d-journal-2"
      val journals = Seq(journal1, journal2)

      "return slice for persistence id" in {
        forEvery(journals) { journal =>
          EventSourcedProvider.sliceForPersistenceId(
            system,
            s"$journal.query",
            journalConfig(journal),
            persistenceId1
          ) shouldBe 594
        }
      }

      "return slices ranges" in {
        forEvery(journals) { journal =>
          EventSourcedProvider.sliceRanges(
            system,
            s"$journal.query",
            journalConfig(journal),
            1
          ) shouldBe Seq(0 until numberOfSlices)
        }
      }
    }

    "using the default plugin" - {
      "return slice for persistence id" in {
        EventSourcedProvider.sliceForPersistenceId(
          system,
          PersistenceTestKitReadJournal.Identifier,
          makeFullPersistenceId("d-id-1")
        ) shouldBe 594
      }

      "return slice ranges" in {
        EventSourcedProvider.sliceRanges(
          system,
          PersistenceTestKitReadJournal.Identifier,
          1
        ) shouldBe Seq(0 until numberOfSlices)
      }
    }

    "negative tests" - {
      // A minimal EventsBySliceQuery that does NOT implement EventTimestampQuery or
      // LoadEventQuery, used to trigger the failure paths in EventsBySlicesSourceProvider
      def minimalEventsBySliceQuery(): EventsBySliceQuery = {
        val delegate =
          PersistenceQuery(system).readJournalFor[EventsBySliceQuery](PersistenceTestKitReadJournal.Identifier)
        new EventsBySliceQuery {
          override def eventsBySlices[Event](
              entityType: String,
              minSlice: Int,
              maxSlice: Int,
              offset: Offset): Source[pekko.persistence.query.typed.EventEnvelope[Event], NotUsed] =
            delegate.eventsBySlices(entityType, minSlice, maxSlice, offset)
          override def sliceForPersistenceId(persistenceId: String): Int =
            delegate.sliceForPersistenceId(persistenceId)
          override def sliceRanges(numberOfRanges: Int): Seq[Range] =
            delegate.sliceRanges(numberOfRanges)
        }
      }

      "fail with IllegalStateException on timestampOf when query does not implement EventTimestampQuery" in {
        val provider = EventSourcedProvider.eventsBySlices[String](
          system,
          minimalEventsBySliceQuery(),
          entityType,
          0,
          numberOfSlices - 1)
        provider
          .asInstanceOf[EventTimestampQuery]
          .timestampOf("pid-neg-1", 1L)
          .failed
          .futureValue shouldBe an[IllegalStateException]
      }

      "fail with IllegalStateException on loadEnvelope when query does not implement LoadEventQuery" in {
        val provider = EventSourcedProvider.eventsBySlices[String](
          system,
          minimalEventsBySliceQuery(),
          entityType,
          0,
          numberOfSlices - 1)
        provider
          .asInstanceOf[LoadEventQuery]
          .loadEnvelope[String]("pid-neg-2", 1L)
          .failed
          .futureValue shouldBe an[IllegalStateException]
      }
    }
  }
}
