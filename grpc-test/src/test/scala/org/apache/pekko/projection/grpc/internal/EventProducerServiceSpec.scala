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
import java.util.concurrent.ConcurrentHashMap

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._

import io.grpc.Status

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.grpc.GrpcClientSettings
import pekko.grpc.GrpcServiceException
import pekko.grpc.scaladsl.Metadata
import pekko.grpc.scaladsl.MetadataBuilder
import pekko.http.scaladsl.Http
import pekko.persistence.Persistence
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.scaladsl.ReadJournal
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.CurrentEventsByPersistenceIdTypedQuery
import pekko.persistence.query.typed.scaladsl.EventsBySliceQuery
import pekko.persistence.query.typed.scaladsl.LoadEventQuery
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.ReplicaId
import pekko.persistence.typed.internal.ReplicatedEventMetadata
import pekko.persistence.typed.internal.VersionVector
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.consumer.GrpcQuerySettings
import pekko.projection.grpc.consumer.scaladsl.GrpcReadJournal
import pekko.projection.grpc.internal.proto.EventProducerServiceClient
import pekko.projection.grpc.internal.proto.EventProducerServicePowerApiHandler
import pekko.projection.grpc.internal.proto.EventTimestampRequest
import pekko.projection.grpc.internal.proto.InitReq
import pekko.projection.grpc.internal.proto.LoadEventRequest
import pekko.projection.grpc.internal.proto.ReplicaInfo
import pekko.projection.grpc.internal.proto.StreamIn
import pekko.projection.grpc.internal.proto.StreamOut
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.producer.javadsl.{ EventProducerSource => JavaEventProducerSource }
import pekko.projection.grpc.producer.javadsl.{ Transformation => JavaTransformation }
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource
import pekko.projection.grpc.producer.scaladsl.EventProducer.Transformation
import pekko.projection.grpc.producer.scaladsl.EventProducerInterceptor
import pekko.projection.grpc.replication.internal.EventOriginFilter
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.TestPublisher
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource
import pekko.testkit.SocketUtil

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

object EventProducerServiceSpec {
  val grpcPort: Int = SocketUtil.temporaryServerAddress("127.0.0.1").getPort

  class TestEventsBySliceQuery()(implicit system: ActorSystem[?]) extends ReadJournal with EventsBySliceQuery {
    private val persistenceExt = Persistence(system)

    private val testPublisherPromise =
      new ConcurrentHashMap[String, Promise[TestPublisher.Probe[EventEnvelope[String]]]]()

    def testPublisher(entityType: String): Future[TestPublisher.Probe[EventEnvelope[String]]] = {
      val promise =
        testPublisherPromise.computeIfAbsent(entityType, _ => Promise[TestPublisher.Probe[EventEnvelope[String]]]())
      promise.future
    }

    override def eventsBySlices[Event](
        entityType: String,
        minSlice: Int,
        maxSlice: Int,
        offset: Offset): Source[EventEnvelope[Event], NotUsed] = {

      TestSource[EventEnvelope[String]]()
        .mapMaterializedValue { probe =>
          val promise =
            testPublisherPromise.computeIfAbsent(entityType, _ => Promise[TestPublisher.Probe[EventEnvelope[String]]]())
          promise.trySuccess(probe)
          NotUsed
        }
        .asInstanceOf[Source[EventEnvelope[Event], NotUsed]]
    }

    override def sliceForPersistenceId(persistenceId: String): Int =
      persistenceExt.sliceForPersistenceId(persistenceId)

    override def sliceRanges(numberOfRanges: Int): Seq[Range] =
      persistenceExt.sliceRanges(numberOfRanges)
  }

  class TestLoadEventQuery()(implicit system: ActorSystem[?]) extends TestEventsBySliceQuery with LoadEventQuery {
    private val envelopes = new ConcurrentHashMap[(String, Long), EventEnvelope[String]]()

    def put(env: EventEnvelope[String]): Unit =
      envelopes.put(env.persistenceId -> env.sequenceNr, env)

    override def loadEnvelope[Event](persistenceId: String, sequenceNr: Long): Future[EventEnvelope[Event]] =
      Future.successful(envelopes.get(persistenceId -> sequenceNr).asInstanceOf[EventEnvelope[Event]])
  }
}

class EventProducerServiceSpec
    extends ScalaTestWithActorTestKit(ConfigFactory.load())
    with AnyWordSpecLike
    with Matchers
    with TestData
    with LogCapturing {
  import EventProducerServiceSpec._

  private implicit val sys: pekko.actor.ActorSystem = system.classicSystem

  private val eventsBySlicesQuery1 = new TestEventsBySliceQuery
  private val eventsBySlicesQuery2 = new TestEventsBySliceQuery
  private val replicatedQuery1 = new TestLoadEventQuery
  private val replicatedQuery2 = new TestLoadEventQuery
  private val transformation =
    Transformation.empty.registerAsyncMapper((event: String) => {
      if (event.contains("*"))
        Future.successful(None)
      else
        Future.successful(Some(event.toUpperCase))
    })
  private val settings = EventProducerSettings(system)
  val entityType1 = nextEntityType()
  val streamId1 = "stream_id_" + entityType1
  val entityType2 = nextEntityType()
  val streamId2 = "stream_id_" + entityType2
  private val replicatedEntityType1 = nextEntityType()
  private val replicatedStreamId1 = "stream_id_" + replicatedEntityType1
  private val replicatedEntityType2 = nextEntityType()
  private val replicatedStreamId2 = "stream_id_" + replicatedEntityType2

  private val notUsedCurrentEventsByPersistenceIdQuery = new CurrentEventsByPersistenceIdTypedQuery {

    override def currentEventsByPersistenceIdTyped[Event](
        persistenceId: String,
        fromSequenceNr: Long,
        toSequenceNr: Long): Source[EventEnvelope[Event], NotUsed] =
      throw new IllegalStateException("Unexpected use of currentEventsByPersistenceId")
  }
  private val notUsedCurrentEventsByPersistenceIdQueries =
    Seq(streamId1, streamId2, replicatedStreamId1, replicatedStreamId2)
      .map(_ -> notUsedCurrentEventsByPersistenceIdQuery)
      .toMap

  private val eventProducerSources = Set(
    EventProducerSource(entityType1, streamId1, transformation, settings),
    EventProducerSource(entityType2, streamId2, transformation, settings),
    EventProducerSource(replicatedEntityType1, replicatedStreamId1, transformation, settings)
      .withReplicatedEventOriginFilter(new EventOriginFilter(ReplicaId("replica1"))),
    EventProducerSource(replicatedEntityType2, replicatedStreamId2, transformation, settings)
      .withReplicatedEventOriginFilter(new EventOriginFilter(ReplicaId("replica1"))))
  val queries: Map[String, TestEventsBySliceQuery] =
    Map(
      streamId1 -> eventsBySlicesQuery1,
      streamId2 -> eventsBySlicesQuery2,
      replicatedStreamId1 -> replicatedQuery1,
      replicatedStreamId2 -> replicatedQuery2)
  private val eventProducerService =
    new EventProducerServiceImpl(
      system,
      queries,
      notUsedCurrentEventsByPersistenceIdQueries,
      eventProducerSources,
      None)

  private def runEventsBySlices(streamIn: Source[StreamIn, NotUsed]) = {
    val probePromise = Promise[TestSubscriber.Probe[StreamOut]]()
    eventProducerService
      .eventsBySlices(streamIn, MetadataBuilder.empty)
      .toMat(TestSink[StreamOut]())(Keep.right)
      .mapMaterializedValue { probe =>
        probePromise.trySuccess(probe)
        NotUsed
      }
      .run()
    val probe = probePromise.future.futureValue
    probe
  }

  private def createEnvelope[Event](
      streamId: String,
      pid: PersistenceId,
      seqNr: Long,
      evt: Event,
      tags: Set[String] = Set.empty): EventEnvelope[Event] = {
    val now = Instant.now()
    EventEnvelope(
      TimestampOffset(Instant.now, Map(pid.id -> seqNr)),
      pid.id,
      seqNr,
      evt,
      now.toEpochMilli,
      pid.entityTypeHint,
      queries(streamId).sliceForPersistenceId(pid.id),
      filtered = false,
      source = "",
      tags)
  }

  private def withProducer[A](source: EventProducerSource)(run: (Int, TestEventsBySliceQuery) => A): A = {
    val readJournal = new TestEventsBySliceQuery
    val service = new EventProducerServiceImpl(
      system,
      Map(source.streamId -> readJournal),
      Map(source.streamId -> notUsedCurrentEventsByPersistenceIdQuery),
      Set(source),
      None)
    val binding = Http()
      .newServerAt("127.0.0.1", 0)
      .adaptSettings(_.withEnableHttp2(true))
      .bind(EventProducerServicePowerApiHandler(service))
      .futureValue
    try run(binding.localAddress.getPort, readJournal)
    finally binding.unbind().futureValue
  }

  private def createReplicatedEnvelope(
      streamId: String,
      pid: PersistenceId,
      seqNr: Long,
      origin: String): EventEnvelope[String] = {
    val env = createEnvelope(streamId, pid, seqNr, s"e-$seqNr")
    withMetadata(env, env.eventOption, origin)
  }

  // events from backtracking don't have the payload
  private def createBacktrackingEnvelope(
      streamId: String,
      pid: PersistenceId,
      seqNr: Long): EventEnvelope[String] = {
    val env = createEnvelope(streamId, pid, seqNr, s"e-$seqNr")
    new EventEnvelope[String](
      env.offset,
      env.persistenceId,
      env.sequenceNr,
      None,
      env.timestamp,
      None,
      env.entityType,
      env.slice)
  }

  private def withMetadata(
      env: EventEnvelope[String],
      event: Option[String],
      origin: String): EventEnvelope[String] =
    new EventEnvelope[String](
      env.offset,
      env.persistenceId,
      env.sequenceNr,
      event,
      env.timestamp,
      Some(ReplicatedEventMetadata(ReplicaId(origin), env.sequenceNr, VersionVector.empty, concurrent = false)),
      env.entityType,
      env.slice)

  private def streamFromProducer(source: EventProducerSource, envelopes: Seq[EventEnvelope[String]]): Seq[StreamOut] =
    withProducer(source) { (port, readJournal) =>
      val client = EventProducerServiceClient(GrpcClientSettings.connectToServiceAt("127.0.0.1", port).withTls(false))
      try {
        val init = StreamIn(StreamIn.Message.Init(InitReq(source.streamId, 0, 1023, offset = None)))
        val result = client.eventsBySlices(Source.single(init).concat(Source.maybe)).runWith(Sink.seq)
        val journalPublisher = readJournal.testPublisher(source.entityType).futureValue
        envelopes.foreach(journalPublisher.sendNext)
        journalPublisher.sendComplete()
        result.futureValue
      } finally client.close().futureValue
    }

  "EventProducerService" must {
    "match single topic levels on the Scala producer before transforming emitted events" in {
      val mapping = Transformation.empty.registerAsyncMapper((event: String) => {
        if (event == "excluded")
          Future.failed(new IllegalStateException("An excluded event reached the transformation"))
        else
          Future.successful(Some(event))
      })
      val source = EventProducerSource(entityType1, streamId1, mapping, settings)
        .withTopicProducerFilter("site/+/temp")
      val tagsAndEvents = Seq(
        Set("other", "site/east/temp") -> "excluded",
        Set("t:site/east/temp") -> "accepted",
        Set("t:site/east/temp/") -> "excluded",
        Set("t:site//temp") -> "accepted",
        Set("t:site/west/humidity") -> "excluded",
        Set("t:site/east/temp", "other") -> "accepted")
      val envelopes = tagsAndEvents.map {
        case (tags, event) => createEnvelope(streamId1, nextPid(entityType1), 1L, event, tags)
      }

      streamFromProducer(source, envelopes).map(_.getEvent.persistenceId) shouldBe
      Seq(envelopes(1).persistenceId, envelopes(3).persistenceId, envelopes(5).persistenceId)
    }

    "match the topic and its descendants on the Java producer with a configured tag prefix" in {
      val customConfig = ConfigFactory.parseString("filter.topic-tag-prefix = \"area:\"")
        .withFallback(system.settings.config.getConfig("pekko.projection.grpc.producer"))
      val source =
        new JavaEventProducerSource(entityType1, streamId1, JavaTransformation.identity,
          EventProducerSettings(customConfig))
          .withTopicProducerFilter("shop/#")
          .asScala
      val tags =
        Seq(Set("area:shop"), Set("area:shop/"), Set("area:shop/east/temp"), Set("t:shop"), Set("area:workshop"))
      val envelopes =
        tags.map(tag => createEnvelope(streamId1, nextPid(entityType1), 1L, "event", tag))

      streamFromProducer(source, envelopes).map(_.getEvent.persistenceId) shouldBe
      Seq(envelopes(0).persistenceId, envelopes(1).persistenceId, envelopes(2).persistenceId)
    }

    "use topic includes from a gRPC consumer without overriding the producer filter" in {
      val source =
        EventProducerSource(entityType1, streamId1, Transformation.identity, settings.withTopicTagPrefix("area:"))
          .withProducerFilter[String](env => !env.tags.contains("blocked-at-producer"))
      val criteria = Seq(
        ConsumerFilter.ExcludeTags(Set("excluded")),
        ConsumerFilter.IncludeTopics(Set("site/east/#")))
      val registry = ConsumerFilter(system).ref
      val readFilter = createTestProbe[ConsumerFilter.CurrentFilter]()
      registry ! ConsumerFilter.UpdateFilter(streamId1, criteria)
      registry ! ConsumerFilter.GetFilter(streamId1, readFilter.ref)
      readFilter.expectMessage(ConsumerFilter.CurrentFilter(streamId1, criteria))

      val tags = Seq(
        Set("excluded", "area:site/west"),
        Set("excluded", "area:site/east"),
        Set("excluded", "area:site/east/temp", "blocked-at-producer"),
        Set("area:site/west"),
        Set("excluded", "t:site/east"))
      val envelopes = tags.map(tag => createEnvelope(streamId1, nextPid(entityType1), 1L, "event", tag))

      withProducer(source) { (port, readJournal) =>
        val consumer = GrpcReadJournal(
          GrpcQuerySettings(streamId1),
          GrpcClientSettings.connectToServiceAt("127.0.0.1", port).withTls(false),
          protobufDescriptors = Nil)
        try {
          val result = consumer.eventsBySlices[String](streamId1, 0, 1023, NoOffset).runWith(Sink.seq)
          val journalPublisher = readJournal.testPublisher(source.entityType).futureValue
          envelopes.foreach(journalPublisher.sendNext)
          journalPublisher.sendComplete()

          result.futureValue.map(_.persistenceId) shouldBe Seq(envelopes(1).persistenceId, envelopes(3).persistenceId)
        } finally consumer.close().futureValue
      }
    }

    "match exact topics and allow a single multi-level wildcard to replace a producer filter" in {
      val source = EventProducerSource(entityType1, streamId1, Transformation.identity, settings)
        .withProducerFilter[Any](_ => false)
      val envelopes = Seq(Set("t:site"), Set("t:site/"), Set("site/"), Set.empty[String])
        .map(tags => createEnvelope[Any](streamId1, nextPid(entityType1), 1L, "event", tags))

      envelopes.map(source.withTopicProducerFilter("site/").producerFilter) shouldBe Seq(false, true, false, false)
      envelopes.map(source.withTopicProducerFilter("#").producerFilter) shouldBe Seq(true, true, true, true)
      envelopes.map(source.producerFilter) shouldBe Seq(false, false, false, false)
    }

    "reject invalid wildcard levels at producer configuration time" in {
      val source = EventProducerSource(entityType1, streamId1, Transformation.identity, settings)
      Seq("", "+site/east", "site/+/room+", "#/site", "site/#/temp", "site/#/#").foreach { expression =>
        intercept[IllegalArgumentException](source.withTopicProducerFilter(expression))
      }
    }

    "default to the standard tag prefix when reading legacy standalone producer configuration" in {
      val legacyConfig = ConfigFactory.parseString("""
        query-plugin-id = "test-query"
        transformation-parallelism = 1
        filter.replay-parallelism = 3
        """)
      val settings = EventProducerSettings(legacyConfig)
      val custom = settings.withTopicTagPrefix("area:")
      settings.topicTagPrefix shouldBe "t:"
      custom.topicTagPrefix shouldBe "area:"
      custom.queryPluginId shouldBe "test-query"
      intercept[IllegalArgumentException](settings.withTopicTagPrefix(""))
    }

    "default the keep alive interval for legacy producer configuration and keep it when changing other settings" in {
      val legacyConfig = ConfigFactory.parseString("""
        query-plugin-id = "test-query"
        transformation-parallelism = 1
        filter.replay-parallelism = 3
        """)
      EventProducerSettings(legacyConfig).keepAliveInterval shouldBe 5.seconds

      val configured =
        EventProducerSettings(ConfigFactory.parseString("keep-alive-interval = 7s").withFallback(legacyConfig))
      configured.keepAliveInterval shouldBe 7.seconds
      configured.withTopicTagPrefix("area:").keepAliveInterval shouldBe 7.seconds
    }

    "emit events" in {
      val initReq = InitReq(streamId1, 0, 1023, offset = None)
      val streamIn = Source
        .single(StreamIn(StreamIn.Message.Init(initReq)))
        .concat(Source.maybe)

      val probe = runEventsBySlices(streamIn)

      probe.request(100)
      val testPublisher =
        eventsBySlicesQuery1.testPublisher(entityType1).futureValue

      val env1 = createEnvelope(streamId1, nextPid(entityType1), 1L, "e-1")
      testPublisher.sendNext(env1)
      val env2 = createEnvelope(streamId1, nextPid(entityType1), 2L, "e-2", tags = Set("tag-a", "tag-b"))
      testPublisher.sendNext(env2)

      val out1 = probe.expectNext()
      out1.getEvent.persistenceId shouldBe env1.persistenceId
      out1.getEvent.seqNr shouldBe env1.sequenceNr

      val out2 = probe.expectNext()
      out2.getEvent.persistenceId shouldBe env2.persistenceId
      out2.getEvent.seqNr shouldBe env2.sequenceNr
      out2.getEvent.tags.toSet shouldBe Set("tag-a", "tag-b")
    }

    "emit filtered events" in {
      val initReq = InitReq(streamId2, 0, 1023, offset = None)
      val streamIn = Source
        .single(StreamIn(StreamIn.Message.Init(initReq)))
        .concat(Source.maybe)

      val probe = runEventsBySlices(streamIn)

      probe.request(100)
      val testPublisher =
        eventsBySlicesQuery2.testPublisher(entityType2).futureValue

      val pid = nextPid(entityType2)
      val env1 = createEnvelope(streamId2, pid, 1L, "e-1")
      testPublisher.sendNext(env1)
      // will be filtered by the transformation
      val env2 = createEnvelope(streamId2, pid, 2L, "e-2*")
      testPublisher.sendNext(env2)
      val env3 = createEnvelope(streamId2, pid, 2L, "e-2")
      testPublisher.sendNext(env3)

      val out1 = probe.expectNext()
      out1.message.isEvent shouldBe true
      out1.getEvent.persistenceId shouldBe env1.persistenceId
      out1.getEvent.seqNr shouldBe env1.sequenceNr

      val out2 = probe.expectNext()
      out2.message.isFilteredEvent shouldBe true
      out2.getFilteredEvent.persistenceId shouldBe env2.persistenceId
      out2.getFilteredEvent.seqNr shouldBe env2.sequenceNr

      val out3 = probe.expectNext()
      out3.message.isEvent shouldBe true
      out3.getEvent.persistenceId shouldBe env3.persistenceId
      out3.getEvent.seqNr shouldBe env3.sequenceNr
    }

    "filter based on event origin" in {
      // the consumer is replica2, which is also connected to replica3, but not to replica4
      val replicaInfo = ReplicaInfo("replica2", List("replica1", "replica3"))
      val initReq = InitReq(replicatedStreamId1, 0, 1023, offset = None, replicaInfo = Some(replicaInfo))
      val probe = runEventsBySlices(Source.single(StreamIn(StreamIn.Message.Init(initReq))).concat(Source.maybe))
      probe.request(100)
      val testPublisher = replicatedQuery1.testPublisher(replicatedEntityType1).futureValue

      val pid = nextPid(replicatedEntityType1)
      def send(seqNr: Long, origin: String): Unit =
        testPublisher.sendNext(createReplicatedEnvelope(replicatedStreamId1, pid, seqNr, origin))

      send(1L, "replica1")
      send(2L, "replica2")
      send(3L, "replica3")
      send(4L, "replica4")
      testPublisher.sendNext(createBacktrackingEnvelope(replicatedStreamId1, pid, 2L))

      // emitted because replica1 is the producer
      probe.expectNext().getEvent.seqNr shouldBe 1L
      // filtered because replica2 is the consumer
      probe.expectNext().getFilteredEvent.seqNr shouldBe 2L
      // filtered because the consumer receives it directly from replica3
      probe.expectNext().getFilteredEvent.seqNr shouldBe 3L
      // emitted because the consumer is not connected to replica4
      probe.expectNext().getEvent.seqNr shouldBe 4L
      // emitted because the origin is not known for events from backtracking, filtered by loadEvent
      probe.expectNext().getEvent.seqNr shouldBe 2L
    }

    "only emit events originating from the producer to consumers that don't send replica info" in {
      val initReq = InitReq(replicatedStreamId2, 0, 1023, offset = None)
      val probe = runEventsBySlices(Source.single(StreamIn(StreamIn.Message.Init(initReq))).concat(Source.maybe))
      probe.request(100)
      val testPublisher = replicatedQuery2.testPublisher(replicatedEntityType2).futureValue

      val pid = nextPid(replicatedEntityType2)
      testPublisher.sendNext(createReplicatedEnvelope(replicatedStreamId2, pid, 1L, "replica1"))
      testPublisher.sendNext(createReplicatedEnvelope(replicatedStreamId2, pid, 2L, "replica4"))

      probe.expectNext().getEvent.seqNr shouldBe 1L
      probe.expectNext().getFilteredEvent.seqNr shouldBe 2L
    }

    "filter loaded events based on event origin" in {
      val pid = nextPid(replicatedEntityType1)
      Seq("replica1", "replica2", "replica3", "replica4").zipWithIndex.foreach {
        case (origin, index) =>
          replicatedQuery1.put(createReplicatedEnvelope(replicatedStreamId1, pid, index + 1L, origin))
      }

      def isLoaded(seqNr: Long, replicaInfo: Option[ReplicaInfo]): Boolean = {
        val response = eventProducerService
          .loadEvent(LoadEventRequest(replicatedStreamId1, pid.id, seqNr, replicaInfo), MetadataBuilder.empty)
          .futureValue
        response.message.isEvent should !==(response.message.isFilteredEvent)
        response.message.isEvent
      }

      val replicaInfo = Some(ReplicaInfo("replica2", List("replica1", "replica3")))
      (1L to 4L).filter(isLoaded(_, replicaInfo)) shouldBe Seq(1L, 4L)
      (1L to 4L).filter(isLoaded(_, None)) shouldBe Seq(1L)
    }

    "keep the snapshot transformation and the event origin filter when converting between the Scala and Java sources" in {
      val originFilter = new EventOriginFilter(ReplicaId("replica1"))
      val scalaSource = EventProducerSource(replicatedEntityType1, replicatedStreamId1, transformation, settings)
        .withStartingFromSnapshots[String, String](snapshot => s"from-$snapshot")
        .withReplicatedEventOriginFilter(originFilter)

      def verify(source: EventProducerSource, expectedEvent: String): Unit = {
        source.replicatedEventOriginFilter shouldBe Some(originFilter)
        source.snapshotTransformation.map(_.apply("snap")) shouldBe Some(expectedEvent)
      }

      verify(scalaSource.withProducerFilter[String](_ => true), "from-snap")

      val javaSource = JavaEventProducerSource.fromScala(scalaSource)
      verify(javaSource.asScala, "from-snap")
      verify(javaSource.withProducerFilter[String](_ => true).asScala, "from-snap")
      verify(javaSource.withTopicProducerFilter("site/#").asScala, "from-snap")

      val replaceSnapshots: java.util.function.Function[Object, String] = snapshot => s"replaced-$snapshot"
      verify(javaSource.withStartingFromSnapshots[String, String](replaceSnapshots).asScala, "replaced-snap")

      // the order in which they are defined must not matter
      val reversed = EventProducerSource(replicatedEntityType1, replicatedStreamId1, transformation, settings)
        .withReplicatedEventOriginFilter(originFilter)
        .withStartingFromSnapshots[String, String](snapshot => s"from-$snapshot")
      verify(reversed, "from-snap")
      verify(JavaEventProducerSource.fromScala(reversed).asScala, "from-snap")
    }

    "intercept and fail requests" in {
      val interceptedProducerService =
        new EventProducerServiceImpl(
          system,
          queries,
          notUsedCurrentEventsByPersistenceIdQueries,
          eventProducerSources,
          Some(new EventProducerInterceptor {
            def intercept(streamId: String, requestMetadata: Metadata): Future[Done] = {
              if (streamId == "nono-direct")
                throw new GrpcServiceException(Status.PERMISSION_DENIED.withDescription("nono-direct"))
              else if (requestMetadata.getText("nono-meta-direct").isDefined)
                throw new GrpcServiceException(Status.PERMISSION_DENIED.withDescription("nono-meta-direct"))
              else if (streamId == "nono-async")
                Future.failed(new GrpcServiceException(Status.PERMISSION_DENIED.withDescription("nono-async")))
              else Future.successful(Done)
            }
          }))

      def assertGrpcStatusDenied(
          fail: Throwable,
          expectedDescription: String,
          status: Status = Status.PERMISSION_DENIED) = {
        fail shouldBe a[GrpcServiceException]
        fail.asInstanceOf[GrpcServiceException].status.getCode shouldBe (status.getCode)
        fail.asInstanceOf[GrpcServiceException].status.getDescription shouldBe expectedDescription
      }

      val directStreamIdFail = interceptedProducerService
        .eventsBySlices(
          Source
            .single(StreamIn(StreamIn.Message.Init(InitReq("nono-direct", 0, 1023, offset = None)))),
          MetadataBuilder.empty)
        .runWith(Sink.head)
        .failed
        .futureValue
      assertGrpcStatusDenied(directStreamIdFail, "nono-direct")

      val directMetaFail = interceptedProducerService
        .eventsBySlices(
          Source
            .single(StreamIn(StreamIn.Message.Init(InitReq("ok", 0, 1023, offset = None)))),
          new MetadataBuilder().addText("nono-meta-direct", "value").build())
        .runWith(Sink.head)
        .failed
        .futureValue
      assertGrpcStatusDenied(directMetaFail, "nono-meta-direct")

      val asyncStreamFail = interceptedProducerService
        .eventsBySlices(
          Source
            .single(StreamIn(StreamIn.Message.Init(InitReq("nono-async", 0, 1023, offset = None)))),
          MetadataBuilder.empty)
        .runWith(Sink.head)
        .failed
        .futureValue
      assertGrpcStatusDenied(asyncStreamFail, "nono-async")

      val passThrough = interceptedProducerService
        .eventsBySlices(
          Source
            .single(StreamIn(StreamIn.Message.Init(InitReq("ok", 0, 1023, offset = None)))),
          MetadataBuilder.empty)
        .runWith(Sink.head)
        .failed
        .futureValue
      // no such stream id so will still fail, but not from interceptor
      assertGrpcStatusDenied(passThrough, "Stream id [ok] is not available for consumption", Status.NOT_FOUND)

      // check the other methods as well for good measure
      val loadFailure =
        interceptedProducerService.loadEvent(LoadEventRequest("nono-async"), MetadataBuilder.empty).failed.futureValue
      assertGrpcStatusDenied(loadFailure, "nono-async")

      val timestampFailure = interceptedProducerService
        .eventTimestamp(EventTimestampRequest("nono-async"), MetadataBuilder.empty)
        .failed
        .futureValue
      assertGrpcStatusDenied(timestampFailure, "nono-async")
    }
  }

  "EventProducerSource" must {
    "identify which source name is empty" in {
      intercept[IllegalArgumentException] {
        EventProducerSource("", streamId1, Transformation.identity, settings)
      }.getMessage should include("Entity type name")

      intercept[IllegalArgumentException] {
        EventProducerSource(entityType1, "", Transformation.identity, settings)
      }.getMessage should include("Stream id")
    }

    "report the missing entity type when adapting a Java source" in {
      intercept[IllegalArgumentException] {
        new JavaEventProducerSource("", streamId1, JavaTransformation.identity, settings).asScala
      }.getMessage should include("Entity type name")
    }
  }

}
