/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2022-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.internal

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Future
import scala.concurrent.Promise

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.Persistence
import pekko.persistence.query.Offset
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.CurrentEventsByPersistenceIdTypedQuery
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.ReplicaId
import pekko.persistence.typed.ReplicationId
import pekko.projection.grpc.internal.proto.EntityIdOffset
import pekko.projection.grpc.internal.proto.ExcludeEntityIds
import pekko.projection.grpc.internal.proto.ExcludeRegexEntityIds
import pekko.projection.grpc.internal.proto.ExcludeTags
import pekko.projection.grpc.internal.proto.FilterCriteria
import pekko.projection.grpc.internal.proto.FilterReq
import pekko.projection.grpc.internal.proto.IncludeEntityIds
import pekko.projection.grpc.internal.proto.IncludeTags
import pekko.projection.grpc.internal.proto.IncludeTopics
import pekko.projection.grpc.internal.proto.PersistenceIdSeqNr
import pekko.projection.grpc.internal.proto.RemoveIncludeTopics
import pekko.projection.grpc.internal.proto.ReplayReq
import pekko.projection.grpc.internal.proto.StreamIn
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.stream.scaladsl.BidiFlow
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource

import org.scalatest.wordspec.AnyWordSpecLike

class FilterStageSpec extends ScalaTestWithActorTestKit("""
    pekko.loglevel = DEBUG
    """) with AnyWordSpecLike with LogCapturing {
  private val entityType = "EntityA"
  private val streamId = "EntityAStream"
  private val otherEntityType = "EntityB"

  private val persistence = Persistence(system)

  private val producerSettings = EventProducerSettings(system)

  private def createEnvelope(
      pid: PersistenceId,
      seqNr: Long,
      evt: String,
      tags: Set[String] = Set.empty): EventEnvelope[Any] = {
    val now = Instant.now()
    EventEnvelope(
      TimestampOffset(Instant.now, Map(pid.id -> seqNr)),
      pid.id,
      seqNr,
      evt,
      now.toEpochMilli,
      pid.entityTypeHint,
      persistence.sliceForPersistenceId(pid.id),
      filtered = false,
      source = "",
      tags = tags)
  }

  private val envelopes = Vector(
    createEnvelope(PersistenceId(entityType, "a"), 1, "a1"),
    createEnvelope(PersistenceId(entityType, "b"), 1, "b1"),
    createEnvelope(PersistenceId(entityType, "c"), 1, "c1"))

  private class Setup {
    def allEnvelopes: Vector[EventEnvelope[Any]] = envelopes

    def initFilter: Iterable[FilterCriteria] = Nil

    def initProducerFilter: EventEnvelope[Any] => Boolean = _ => true

    def envelopesFor(entityId: String): Vector[EventEnvelope[Any]] =
      allEnvelopes.filter(_.persistenceId == PersistenceId(entityType, entityId).id)

    private val eventsByPersistenceIdConcurrency = new AtomicInteger()

    private def testCurrentEventsByPersistenceIdQuery(allEnvelopes: Vector[EventEnvelope[Any]]) =
      new CurrentEventsByPersistenceIdTypedQuery {

        override def currentEventsByPersistenceIdTyped[Event](
            persistenceId: String,
            fromSequenceNr: Long,
            toSequenceNr: Long): Source[EventEnvelope[Event], NotUsed] = {
          val filtered = allEnvelopes
            .filter(env => env.persistenceId == persistenceId && env.sequenceNr >= fromSequenceNr)
            .sortBy(_.sequenceNr)
            .map(_.asInstanceOf[EventEnvelope[Event]])
          // simulate initial delay for more realistic testing, and concurrency check
          import scala.concurrent.duration._

          import pekko.pattern.{ after => futureAfter }
          if (eventsByPersistenceIdConcurrency.incrementAndGet() > producerSettings.replayParallelism)
            throw new IllegalStateException("Unexpected, too many concurrent calls to currentEventsByPersistenceId")
          Source
            .futureSource(futureAfter(10.millis) {
              eventsByPersistenceIdConcurrency.decrementAndGet()
              Future.successful(Source(filtered))
            })
            .mapMaterializedValue(_ => NotUsed)
        }
      }

    def currentEventsByPersistenceIdQuery: CurrentEventsByPersistenceIdTypedQuery =
      testCurrentEventsByPersistenceIdQuery(allEnvelopes)

    private val envPublisherPromise = Promise[TestPublisher.Probe[EventEnvelope[Any]]]()
    private val envSource: Source[EventEnvelope[Any], ?] =
      TestSource()
        .mapMaterializedValue(envPublisherPromise.success)
    private val envFlow: Flow[StreamIn, EventEnvelope[Any], NotUsed] =
      BidiFlow
        .fromGraph(
          new FilterStage(
            streamId,
            entityType,
            0 until persistence.numberOfSlices,
            initFilter,
            currentEventsByPersistenceIdQuery,
            producerFilter = initProducerFilter,
            replayParallelism = producerSettings.replayParallelism,
            topicTagPrefix = producerSettings.topicTagPrefix))
        .join(Flow.fromSinkAndSource(Sink.ignore, envSource))
    private val streamIn: Source[StreamIn, TestPublisher.Probe[StreamIn]] = TestSource()

    val (inPublisher, outProbe) = streamIn.via(envFlow).toMat(TestSink())(Keep.both).run()
    val envPublisher = envPublisherPromise.future.futureValue
  }

  "FilterStage" must {
    "emit EventEnvelope" in new Setup {
      allEnvelopes.foreach(envPublisher.sendNext)
      outProbe.request(10)
      outProbe.expectNextN(envelopes.size) shouldBe envelopes
    }

    "use init filter" in new Setup {
      override lazy val initFilter =
        List(FilterCriteria(FilterCriteria.Message.ExcludeEntityIds(ExcludeEntityIds(List("b")))))
      allEnvelopes.foreach(envPublisher.sendNext)
      outProbe.request(10)
      val expected = envelopes.filterNot(_.persistenceId == PersistenceId(entityType, "b").id)
      outProbe.expectNextN(expected.size) shouldBe expected
    }

    "use filter request" in new Setup {
      override lazy val allEnvelopes = envelopes ++
        Vector(
          createEnvelope(PersistenceId(entityType, "d"), 1, "d1", tags = Set("t1")),
          createEnvelope(PersistenceId(entityType, "d"), 2, "d2"))

      val filterCriteria = List(
        FilterCriteria(FilterCriteria.Message.ExcludeTags(ExcludeTags(List("t1")))),
        FilterCriteria(FilterCriteria.Message.ExcludeEntityIds(ExcludeEntityIds(List("b")))))
      inPublisher.sendNext(StreamIn(StreamIn.Message.Filter(FilterReq(filterCriteria))))

      allEnvelopes.foreach(envPublisher.sendNext)
      outProbe.request(10)
      outProbe.expectNext(envelopesFor("a").head)
      // b filtered out by ExcludeEntityIds
      outProbe.expectNext(envelopesFor("c").head)
      // d1 filtered out by ExcludeTags
      outProbe.expectNext(envelopesFor("d").last)
      outProbe.expectNoMessage()
    }

    "update topic criteria without filtering entity replay" in new Setup {
      override lazy val initFilter =
        Seq(
          FilterCriteria(FilterCriteria.Message.ExcludeTags(ExcludeTags(Seq("excluded")))),
          FilterCriteria(FilterCriteria.Message.IncludeTopics(IncludeTopics(Seq("site/old/#")))))
      override lazy val allEnvelopes =
        Vector(createEnvelope(PersistenceId(entityType, "replayed"), 1, "replayed", Set("excluded")))

      val firstTopic = createEnvelope(PersistenceId(entityType, "old"), 1, "old", Set("excluded", "t:site/old"))
      val secondTopic = createEnvelope(PersistenceId(entityType, "new"), 1, "new", Set("excluded", "t:site/new"))
      val filtered = createEnvelope(PersistenceId(entityType, "filtered"), 1, "excluded", Set("excluded"))
      outProbe.request(1)
      envPublisher.sendNext(secondTopic)
      envPublisher.sendNext(firstTopic)
      outProbe.expectNext(firstTopic)

      val changed = Seq(
        FilterCriteria(FilterCriteria.Message.RemoveIncludeTopics(RemoveIncludeTopics(Seq("site/old/#")))),
        FilterCriteria(FilterCriteria.Message.IncludeTopics(IncludeTopics(Seq("site/new/#")))))
      inPublisher.sendNext(StreamIn(StreamIn.Message.Filter(FilterReq(changed))))
      inPublisher.sendNext(StreamIn(StreamIn.Message.Replay(
        ReplayReq(Seq(PersistenceIdSeqNr(allEnvelopes.head.persistenceId, 1L))))))
      outProbe.request(3)
      // This event stays excluded under either filter. Complete any normal pull that may be outstanding
      // when the replay starts. Receiving the replay confirms the preceding filter update was processed.
      envPublisher.sendNext(filtered)
      outProbe.expectNext(allEnvelopes.head)

      envPublisher.sendNext(firstTopic)
      envPublisher.sendNext(secondTopic)
      outProbe.expectNext(secondTopic)
      envPublisher.sendComplete()
      outProbe.expectComplete()
    }

    "apply producer filter before consumer filters" in new Setup {

      val envFilterProbe = createTestProbe[Offset]()
      override def initProducerFilter = { envelope =>
        envFilterProbe.ref ! envelope.offset
        envelope.tags.contains("replicate-it")
      }

      val envelopes = Vector(
        createEnvelope(PersistenceId(entityType, "a"), 1, "a1"),
        createEnvelope(PersistenceId(entityType, "b"), 1, "b1"),
        createEnvelope(PersistenceId(entityType, "c"), 1, "c1"),
        createEnvelope(PersistenceId(entityType, "a"), 1, "a2", tags = Set("replicate-it")))

      envelopes.foreach(envPublisher.sendNext)
      outProbe.request(10)
      // each goes through the envelope filter
      envFilterProbe.receiveMessages(envelopes.size)
      // only last should be let through, consumer filter would allow all,
      // (consumer will trigger replay if not first seqnr once the envelope gets there)
      outProbe.expectNext() shouldBe envelopes.last
    }

    "replay from IncludeEntityIds in FilterReq" in new Setup {
      // some more envelopes
      override lazy val allEnvelopes = envelopes ++
        Vector(
          createEnvelope(PersistenceId(entityType, "d"), 1, "d1"),
          createEnvelope(PersistenceId(entityType, "d"), 2, "d2"))

      val filterCriteria = List(
        FilterCriteria(FilterCriteria.Message.ExcludeMatchingEntityIds(ExcludeRegexEntityIds(List(".*")))),
        FilterCriteria(
          FilterCriteria.Message.IncludeEntityIds(
            IncludeEntityIds(List(EntityIdOffset("b", 1L), EntityIdOffset("c", 1L))))))
      inPublisher.sendNext(StreamIn(StreamIn.Message.Filter(FilterReq(filterCriteria))))

      outProbe.request(10)
      // no guarantee of order between b and c
      outProbe.expectNextN(2).map(_.event).toSet shouldBe Set("b1", "c1")
      outProbe.expectNoMessage()

      // replay done, now from ordinary envSource
      allEnvelopes.foreach(envPublisher.sendNext)
      outProbe.expectNext(envelopesFor("b").head)
      outProbe.expectNext(envelopesFor("c").head)
      outProbe.expectNoMessage()

      val filterCriteria2 =
        List(FilterCriteria(FilterCriteria.Message.IncludeEntityIds(IncludeEntityIds(List(EntityIdOffset("d", 1L))))))
      inPublisher.sendNext(StreamIn(StreamIn.Message.Filter(FilterReq(filterCriteria2))))
      // it will not emit replayed event until there is some progress from the ordinary envSource, probably ok
      outProbe.expectNoMessage()
      envPublisher.sendNext(createEnvelope(PersistenceId(entityType, "e"), 1, "e1"))
      outProbe.expectNext().event shouldBe "d1"
      outProbe.expectNext().event shouldBe "d2"
    }

    "replay from ReplayReq" in new Setup {
      // some more envelopes
      override lazy val allEnvelopes = envelopes ++
        Vector(
          createEnvelope(PersistenceId(entityType, "d"), 1, "d1"),
          createEnvelope(PersistenceId(entityType, "d"), 2, "d2", tags = Set("WIP")))

      // filter should not exclude events from replay, e.g. d1 without the WIP tag
      val filterCriteria = List(
        FilterCriteria(FilterCriteria.Message.ExcludeMatchingEntityIds(ExcludeRegexEntityIds(List(".*")))),
        FilterCriteria(FilterCriteria.Message.IncludeTags(IncludeTags(List("WIP")))))
      inPublisher.sendNext(StreamIn(StreamIn.Message.Filter(FilterReq(filterCriteria))))

      inPublisher.sendNext(
        StreamIn(
          StreamIn.Message.Replay(ReplayReq(List(
            PersistenceIdSeqNr(PersistenceId(entityType, "b").id, 1L),
            PersistenceIdSeqNr(PersistenceId(entityType, "c").id, 1L))))))

      outProbe.request(10)
      // no guarantee of order between b and c
      outProbe.expectNextN(2).map(_.event).toSet shouldBe Set("b1", "c1")
      outProbe.expectNoMessage()

      inPublisher.sendNext(
        StreamIn(StreamIn.Message.Replay(ReplayReq(List(PersistenceIdSeqNr(PersistenceId(entityType, "d").id, 1L))))))
      // it will not emit replayed event until there is some progress from the ordinary envSource, probably ok
      outProbe.expectNoMessage()
      envPublisher.sendNext(createEnvelope(PersistenceId(entityType, "e"), 1, "e1", tags = Set("WIP")))
      outProbe.expectNext().event shouldBe "e1"
      outProbe.expectNext().event shouldBe "d1"
      outProbe.expectNext().event shouldBe "d2"
    }

    "replay from ReplayReq with RES ReplicaId" in new Setup {
      // some more envelopes
      override lazy val allEnvelopes = Vector(
        createEnvelope(ReplicationId(entityType, "a", ReplicaId("A")).persistenceId, 1, "a1"),
        createEnvelope(ReplicationId(entityType, "a", ReplicaId("B")).persistenceId, 1, "b1"),
        createEnvelope(ReplicationId(entityType, "a", ReplicaId("A")).persistenceId, 2, "a2"))

      envPublisher.sendNext(allEnvelopes.last)
      outProbe.request(10)
      outProbe.expectNext().event shouldBe "a2"

      inPublisher.sendNext(
        StreamIn(StreamIn.Message.Replay(
          ReplayReq(List(PersistenceIdSeqNr(ReplicationId(entityType, "a", ReplicaId("A")).persistenceId.id, 1L))))))
      // it will not emit replayed event until there is some progress from the ordinary envSource, probably ok
      envPublisher.sendNext(createEnvelope(PersistenceId(entityType, "e"), 1, "e1"))
      outProbe.expectNext().event shouldBe "e1"
      outProbe.expectNext().event shouldBe "a1"
      outProbe.expectNext().event shouldBe "a2"

      // but ignored if it's a request for another replicaId
      inPublisher.sendNext(
        StreamIn(StreamIn.Message.Replay(
          ReplayReq(List(PersistenceIdSeqNr(ReplicationId(entityType, "a", ReplicaId("B")).persistenceId.id, 1L))))))
      outProbe.expectNoMessage()
    }

    "ignore ReplayReq for persistence ids of other entity types or malformed persistence ids" in new Setup {
      override lazy val allEnvelopes = envelopes ++
        Vector(
          createEnvelope(PersistenceId(otherEntityType, "x"), 1, "x1"),
          createEnvelope(ReplicationId(otherEntityType, "y", ReplicaId("A")).persistenceId, 1, "y1"))

      inPublisher.sendNext(
        StreamIn(
          StreamIn.Message.Replay(ReplayReq(List(
            PersistenceIdSeqNr(PersistenceId(otherEntityType, "x").id, 1L),
            PersistenceIdSeqNr(ReplicationId(otherEntityType, "y", ReplicaId("A")).persistenceId.id, 1L),
            // malformed persistence id, trailing separator
            PersistenceIdSeqNr(s"$entityType|z|", 1L),
            PersistenceIdSeqNr(PersistenceId(entityType, "b").id, 1L))))))

      outProbe.request(10)
      outProbe.expectNext().event shouldBe "b1"
      outProbe.expectNoMessage()
    }

    "map replicated entity ids in filter criteria with the entity type" in new Setup {
      // streamId is different from entityType in this spec
      override lazy val allEnvelopes = envelopes ++
        Vector(
          createEnvelope(ReplicationId(entityType, "a", ReplicaId("A")).persistenceId, 1, "a1"),
          createEnvelope(ReplicationId(entityType, "a", ReplicaId("A")).persistenceId, 2, "a2"),
          createEnvelope(ReplicationId(entityType, "b", ReplicaId("A")).persistenceId, 1, "b1"))

      val filterCriteria = List(
        FilterCriteria(FilterCriteria.Message.IncludeEntityIds(IncludeEntityIds(List(EntityIdOffset("a|A", 1L))))),
        FilterCriteria(FilterCriteria.Message.ExcludeEntityIds(ExcludeEntityIds(List("b|A")))))
      inPublisher.sendNext(StreamIn(StreamIn.Message.Filter(FilterReq(filterCriteria))))

      outProbe.request(10)
      // replay of a|A triggered by IncludeEntityIds
      outProbe.expectNext().event shouldBe "a1"
      outProbe.expectNext().event shouldBe "a2"
      outProbe.expectNoMessage()

      // b|A excluded by ExcludeEntityIds
      envPublisher.sendNext(allEnvelopes.last)
      outProbe.expectNoMessage()
      envPublisher.sendNext(envelopesFor("c").head)
      outProbe.expectNext().event shouldBe "c1"
    }

    "handle many replay requests" in new Setup {
      lazy val entityIds = (1 to 20).map(n => s"entity-$n")
      override lazy val allEnvelopes = envelopes ++
        entityIds.map(id => createEnvelope(PersistenceId(entityType, id), 1, id))

      inPublisher.sendNext(
        StreamIn(StreamIn.Message.Replay(
          ReplayReq(entityIds.take(7).map(id => PersistenceIdSeqNr(PersistenceId(entityType, id).id, 1L))))))
      inPublisher.sendNext(
        StreamIn(StreamIn.Message.Replay(
          ReplayReq(entityIds.slice(7, 10).map(id => PersistenceIdSeqNr(PersistenceId(entityType, id).id, 1L))))))
      inPublisher.sendNext(
        StreamIn(StreamIn.Message.Replay(
          ReplayReq(entityIds.drop(10).map(id => PersistenceIdSeqNr(PersistenceId(entityType, id).id, 1L))))))

      outProbe.request(100)
      // no guarantee of order between different entityIds
      outProbe.expectNextN(entityIds.size).map(_.persistenceId).toSet shouldBe
      entityIds
        .map(PersistenceId(entityType, _).id)
        .toSet
      outProbe.expectNoMessage()

      envPublisher.sendComplete()
    }

    "cancel replay streams that are still in progress when stopped" in new Setup {
      val replayStarted = createTestProbe[String]()
      val replayCancelled = createTestProbe[String]()

      override def currentEventsByPersistenceIdQuery: CurrentEventsByPersistenceIdTypedQuery =
        new CurrentEventsByPersistenceIdTypedQuery {
          override def currentEventsByPersistenceIdTyped[Event](
              persistenceId: String,
              fromSequenceNr: Long,
              toSequenceNr: Long): Source[EventEnvelope[Event], NotUsed] =
            // never emits, so that the replay is still in progress when the stage is stopped
            Source
              .never[EventEnvelope[Event]]
              .watchTermination { (_, terminated) =>
                replayStarted.ref ! persistenceId
                terminated.onComplete(_ => replayCancelled.ref ! persistenceId)(system.executionContext)
                NotUsed
              }
        }

      val pid = PersistenceId(entityType, "b").id
      outProbe.request(10)
      inPublisher.sendNext(StreamIn(StreamIn.Message.Replay(ReplayReq(List(PersistenceIdSeqNr(pid, 1L))))))

      replayStarted.expectMessage(pid)
      replayCancelled.expectNoMessage()

      outProbe.cancel()
      replayCancelled.expectMessage(pid)
    }

  }

}
