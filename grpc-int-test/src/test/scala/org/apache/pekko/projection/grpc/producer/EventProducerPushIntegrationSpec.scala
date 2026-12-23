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

package org.apache.pekko.projection.grpc.producer

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.ActorTestKit
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.testkit.typed.scaladsl.TestProbe
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.grpc.GrpcClientSettings
import pekko.grpc.GrpcServiceException
import pekko.grpc.scaladsl.Metadata
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.HttpRequest
import pekko.http.scaladsl.model.HttpResponse
import pekko.persistence.FilteredPayload
import pekko.persistence.query.Offset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.projection.ProjectionBehavior
import pekko.projection.ProjectionContext
import pekko.projection.ProjectionId
import pekko.projection.eventsourced.scaladsl.EventSourcedProvider
import pekko.projection.grpc.TestContainerConf
import pekko.projection.grpc.TestData
import pekko.projection.grpc.TestDbLifecycle
import pekko.projection.grpc.TestEntity
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination
import pekko.projection.grpc.internal.EventPusherConsumerServiceImpl
import pekko.projection.grpc.internal.ProtoAnySerialization
import pekko.projection.grpc.internal.proto.ConsumeEventIn
import pekko.projection.grpc.internal.proto.ConsumeEventOut
import pekko.projection.grpc.internal.proto.EventConsumerServicePowerApi
import pekko.projection.grpc.internal.proto.EventConsumerServicePowerApiHandler
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource
import pekko.projection.grpc.producer.scaladsl.EventProducer.Transformation
import pekko.projection.grpc.producer.scaladsl.EventProducerPush
import pekko.projection.r2dbc.scaladsl.R2dbcProjection
import pekko.projection.scaladsl.Handler
import pekko.stream.scaladsl.FlowWithContext
import pekko.stream.scaladsl.Source
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.grpc.Status
import org.scalatest.concurrent.PatienceConfiguration.Timeout
import org.scalatest.wordspec.AnyWordSpecLike

object EventProducerPushIntegrationSpec {

  private val ConsumerJournalTable = "event_journal_push_consumer"
  private val ConsumerOffsetTable = "projection_timestamp_offset_store_push_consumer"

  val producerConfig: Config = ConfigFactory.parseString("""
    pekko.persistence.r2dbc.query.refresh-interval = 200 millis
    pekko.projection.grpc.producer.query-plugin-id = "pekko.persistence.r2dbc.query"
    pekko.actor.testkit.typed.filter-leeway = 10s
    """)

  // The consumer has its own journal, as if it had been in another database
  val consumerConfig: Config = ConfigFactory.parseString(s"""
    pekko.persistence.r2dbc {
      journal.table = "$ConsumerJournalTable"
      query.table = "$ConsumerJournalTable"
      query.refresh-interval = 200 millis
    }
    pekko.projection.r2dbc.offset-store.timestamp-offset-table = "$ConsumerOffsetTable"
    """)

  /** The connection is lost at the given points, once for each. */
  final class Faults {
    val received = new ConcurrentLinkedQueue[(String, Long)]()
    private val beforeCommit = new ConcurrentLinkedQueue[(String, Long)]()
    private val beforeAck = new ConcurrentLinkedQueue[(String, Long)]()

    def disconnectBeforeCommit(pid: String, seqNr: Long): Unit = beforeCommit.add((pid, seqNr))
    def disconnectBeforeAck(pid: String, seqNr: Long): Unit = beforeAck.add((pid, seqNr))
    def remaining: Int = beforeCommit.size + beforeAck.size
    def receivedSeqNrs(pid: String): Seq[Long] = received.asScala.toVector.collect { case (`pid`, seqNr) => seqNr }

    private def disconnect(): Nothing = throw new GrpcServiceException(Status.UNAVAILABLE)

    def decorate(delegate: EventConsumerServicePowerApi): EventConsumerServicePowerApi =
      new EventConsumerServicePowerApi {
        override def consumeEvent(
            in: Source[ConsumeEventIn, NotUsed],
            metadata: Metadata): Source[ConsumeEventOut, NotUsed] =
          delegate
            .consumeEvent(
              in.map { message =>
                val key = message.message match {
                  case ConsumeEventIn.Message.Event(e)         => Some((e.persistenceId, e.seqNr))
                  case ConsumeEventIn.Message.FilteredEvent(e) => Some((e.persistenceId, e.seqNr))
                  case _                                       => None
                }
                key.foreach { k =>
                  received.add(k)
                  if (beforeCommit.remove(k)) disconnect()
                }
                message
              },
              metadata)
            .map { out =>
              // the ack from the service means that the event has been stored
              out.message.ack.foreach(ack => if (beforeAck.remove((ack.persistenceId, ack.seqNr))) disconnect())
              out
            }
      }
  }

  final case class Processed(pid: String, seqNr: Long, event: String)
}

class EventProducerPushIntegrationSpec(testContainerConf: TestContainerConf)
    extends ScalaTestWithActorTestKit(
      EventProducerPushIntegrationSpec.producerConfig.withFallback(testContainerConf.config))
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {
  import EventProducerPushIntegrationSpec._

  def this() = this(new TestContainerConf)

  override def typedSystem: ActorSystem[?] = system

  private val longTimeout = Timeout(30.seconds)

  override protected def afterAll(): Unit = {
    super.afterAll()
    testContainerConf.stop()
  }

  /** A consumer in its own ActorSystem, that can be stopped and started again with the same database. */
  private class Consumer(port: Int) {
    val kit: ActorTestKit =
      ActorTestKit("EventProducerPushConsumer", consumerConfig.withFallback(testContainerConf.config))
    implicit val system: ActorSystem[?] = kit.system

    def destination(streamId: String): EventProducerPushDestination =
      EventProducerPushDestination(streamId, protobufDescriptors = Nil)

    def bind(handler: HttpRequest => Future[HttpResponse]): Unit =
      Http().newServerAt("127.0.0.1", port).bind(handler).futureValue

    def bind(faults: Faults, destination: EventProducerPushDestination): Unit =
      bind(
        EventConsumerServicePowerApiHandler(
          faults.decorate(new EventPusherConsumerServiceImpl(Set(destination), ProtoAnySerialization.Prefer.Scala))))

    /** Projection of the events that have been stored in the consumer journal. */
    def spawnProjection(name: String, entityType: String): TestProbe[Processed] = {
      val probe = kit.createTestProbe[Processed]()
      kit.spawn(
        ProjectionBehavior(
          R2dbcProjection
            .atLeastOnceAsync(
              ProjectionId(name, "0-1023"),
              settings = None,
              EventSourcedProvider
                .eventsBySlices[String](system, R2dbcReadJournal.Identifier, entityType, 0, 1023),
              () =>
                new Handler[EventEnvelope[String]] {
                  override def process(envelope: EventEnvelope[String]): Future[Done] = {
                    probe.ref ! Processed(envelope.persistenceId, envelope.sequenceNr, envelope.event)
                    Future.successful(Done)
                  }
                })
            .withSaveOffset(1, Duration.Zero)))
      probe
    }

    def stop(): Unit = kit.shutdownTestKit()
  }

  private def withConsumer[T](port: Int)(f: Consumer => T): T = {
    val consumer = new Consumer(port)
    try f(consumer)
    finally consumer.stop()
  }

  private def clientSettings(port: Int): GrpcClientSettings =
    GrpcClientSettings.connectToServiceAt("127.0.0.1", port).withTls(false)

  private def spawnPush(
      name: String,
      entityType: String,
      handler: FlowWithContext[EventEnvelope[String], ProjectionContext, Done, ProjectionContext, NotUsed])
      : ActorRef[ProjectionBehavior.Command] =
    spawn(
      ProjectionBehavior(
        R2dbcProjection
          .atLeastOnceFlow[Offset, EventEnvelope[String]](
            ProjectionId(name, "0-1023"),
            settings = None,
            EventSourcedProvider.eventsBySlices[String](system, R2dbcReadJournal.Identifier, entityType, 0, 1023),
            handler)
          .withSaveOffset(1, Duration.Zero)
          .withRestartBackoff(200.millis, 500.millis, 0.1)))

  private def stopProjection(projection: ActorRef[ProjectionBehavior.Command]): Unit = {
    val probe = createTestProbe[Nothing]()
    projection ! ProjectionBehavior.Stop
    probe.expectTerminated(projection, 30.seconds)
  }

  private def persist(pid: PersistenceId, events: String*): Unit = {
    val entity = spawn(TestEntity(pid))
    events.foreach(entity ! TestEntity.Persist(_))
    val done = createTestProbe[Done]()
    entity ! TestEntity.Stop(done.ref)
    done.receiveMessage(10.seconds)
    done.expectTerminated(entity)
  }

  private def offsetSeqNr(table: String, projectionName: String, pid: String): Option[Long] =
    r2dbcExecutor
      .selectOne("offset")(
        _.createStatement(
          s"SELECT max(seq_nr) AS seq_nr FROM $table WHERE projection_name = $$1 AND persistence_id = $$2")
          .bind(0, projectionName)
          .bind(1, pid),
        row => Option(row.get("seq_nr", classOf[java.lang.Long])).map(_.longValue))
      .futureValue
      .flatten

  private def eventuallyOffset(table: String, projectionName: String, pid: String, seqNr: Long): Unit =
    eventually(longTimeout) {
      offsetSeqNr(table, projectionName, pid) shouldBe Some(seqNr)
    }

  /** Sequence numbers and if there is a payload */
  private def stored(pid: String): Seq[(Long, Boolean)] = {
    val filteredSerId =
      pekko.serialization.SerializationExtension(system).findSerializerFor(FilteredPayload).identifier
    r2dbcExecutor
      .select("journal")(
        _.createStatement(
          s"SELECT seq_nr, event_ser_id FROM $ConsumerJournalTable WHERE persistence_id = $$1 ORDER BY seq_nr")
          .bind(0, pid),
        row =>
          row.get("seq_nr", classOf[java.lang.Long]).longValue ->
          (row.get("event_ser_id", classOf[Integer]).intValue != filteredSerId))
      .futureValue
  }

  private val producerOffsetTable = "projection_timestamp_offset_store"

  "Event producer push" should {

    "recover from lost connections and restarts without losing, duplicating or reordering events" in {
      val entityType = nextEntityType()
      val pid1 = nextPid(entityType)
      val pid2 = nextPid(entityType)
      val streamId = "push-restart"
      val producerName = "push-restart-producer"
      val consumerName = "push-restart-consumer"
      val port = pekko.testkit.SocketUtil.temporaryLocalPort()

      val faults = new Faults
      faults.disconnectBeforeCommit(pid1.id, 2)
      faults.disconnectBeforeAck(pid1.id, 4)

      def startPush() =
        spawnPush(
          producerName,
          entityType,
          EventProducerPush[String](
            "producer-1",
            EventProducerSource(entityType, streamId, Transformation.identity, EventProducerSettings(system)),
            clientSettings(port)).handler())

      def events(pid: PersistenceId, seqNrs: Range) = seqNrs.map(n => s"${pid.id}-$n")
      def processed(pid: PersistenceId, seqNrs: Range) = seqNrs.map(n => Processed(pid.id, n, s"${pid.id}-$n"))

      withConsumer(port) { consumer =>
        consumer.bind(faults, consumer.destination(streamId))
        val probe = consumer.spawnProjection(consumerName, entityType)

        persist(pid1, events(pid1, 1 to 5): _*)
        persist(pid2, events(pid2, 1 to 5): _*)
        val push = startPush()

        val result = probe.receiveMessages(10, 30.seconds).groupBy(_.pid)
        result(pid1.id) shouldBe processed(pid1, 1 to 5)
        result(pid2.id) shouldBe processed(pid2, 1 to 5)
        faults.remaining shouldBe 0
        // sent again after each of the lost connections
        faults.receivedSeqNrs(pid1.id).count(_ == 2) should be >= 2
        faults.receivedSeqNrs(pid1.id).count(_ == 4) should be >= 2

        eventuallyOffset(producerOffsetTable, producerName, pid1.id, 5)
        eventuallyOffset(producerOffsetTable, producerName, pid2.id, 5)
        eventuallyOffset(ConsumerOffsetTable, consumerName, pid1.id, 5)
        eventuallyOffset(ConsumerOffsetTable, consumerName, pid2.id, 5)
        stopProjection(push)
      }

      // both sides are restarted, and continue where they were
      faults.received.clear()
      persist(pid1, events(pid1, 6 to 8): _*)
      withConsumer(port) { consumer =>
        consumer.bind(faults, consumer.destination(streamId))
        val probe = consumer.spawnProjection(consumerName, entityType)
        val push = startPush()

        probe.receiveMessages(3, 30.seconds) shouldBe processed(pid1, 6 to 8)
        eventuallyOffset(producerOffsetTable, producerName, pid1.id, 8)
        faults.receivedSeqNrs(pid1.id) shouldBe Seq(6L, 7L, 8L)
        faults.receivedSeqNrs(pid2.id) shouldBe Nil
        stopProjection(push)
      }

      stored(pid1.id) shouldBe (1L to 8L).map(_ -> true)
      stored(pid2.id) shouldBe (1L to 5L).map(_ -> true)
    }

    "continue when the consumer is restarted while the producer is running" in {
      val entityType = nextEntityType()
      val pid = nextPid(entityType)
      val streamId = "push-consumer-restart"
      val port = pekko.testkit.SocketUtil.temporaryLocalPort()
      val push = spawnPush(
        "push-consumer-restart-producer",
        entityType,
        EventProducerPush[String](
          "producer-1",
          EventProducerSource(entityType, streamId, Transformation.identity, EventProducerSettings(system)),
          clientSettings(port)).handler())

      withConsumer(port) { consumer =>
        consumer.bind(new Faults, consumer.destination(streamId))
        persist(pid, "a", "b")
        eventually(longTimeout)(stored(pid.id) shouldBe Seq(1L -> true, 2L -> true))
      }
      persist(pid, "c")
      withConsumer(port) { consumer =>
        consumer.bind(new Faults, consumer.destination(streamId))
        eventually(longTimeout)(stored(pid.id) shouldBe Seq(1L -> true, 2L -> true, 3L -> true))
      }
      stopProjection(push)
    }

    "store placeholders for filtered events, that are not passed to the handler" in {
      val entityType = nextEntityType()
      val pid = nextPid(entityType)
      val excludedPid = nextPid(entityType)
      val excludedEntityId = PersistenceId.extractEntityId(excludedPid.id)
      val streamId = "push-filter"
      val producerName = "push-filter-producer"
      val consumerName = "push-filter-consumer"
      val port = pekko.testkit.SocketUtil.temporaryLocalPort()

      withConsumer(port) { consumer =>
        consumer.bind(
          new Faults,
          consumer.destination(streamId)
            .withConsumerFilters(List(ConsumerFilter.ExcludeEntityIds(Set(excludedEntityId))))
            .withTransformation(EventProducerPushDestination.Transformation.identity.registerMapper((event: String) =>
              if (event.startsWith("consumer-drop")) None else Some(event))))
        val probe = consumer.spawnProjection(consumerName, entityType)

        persist(pid, "a", "producer-drop", "b", "consumer-drop", "transformation-drop")
        persist(excludedPid, "x", "y")

        val push = spawnPush(
          producerName,
          entityType,
          EventProducerPush[String](
            "producer-1",
            EventProducerSource(
              entityType,
              streamId,
              Transformation.identity.registerMapper((event: String) =>
                if (event.startsWith("transformation-drop")) None else Some(event)),
              EventProducerSettings(system))
              .withProducerFilter[String](_.event != "producer-drop"),
            clientSettings(port)).handler())

        probe.receiveMessages(2, 30.seconds) shouldBe Seq(Processed(pid.id, 1, "a"), Processed(pid.id, 3, "b"))

        // offsets of the filtered events are stored by both sides
        eventuallyOffset(producerOffsetTable, producerName, pid.id, 5)
        eventuallyOffset(producerOffsetTable, producerName, excludedPid.id, 2)
        eventuallyOffset(ConsumerOffsetTable, consumerName, pid.id, 5)
        eventuallyOffset(ConsumerOffsetTable, consumerName, excludedPid.id, 2)
        probe.expectNoMessage()

        stored(pid.id) shouldBe Seq(1L -> true, 2L -> false, 3L -> true, 4L -> false, 5L -> false)
        stored(excludedPid.id) shouldBe Seq(1L -> false, 2L -> false)
        stopProjection(push)
      }
    }

    "work with the Java API, connection metadata and interceptor" in {
      import pekko.projection.grpc.consumer.{ javadsl => consumerdsl }
      import pekko.projection.grpc.producer.{ javadsl => producerdsl }

      val entityType = nextEntityType()
      val pid = nextPid(entityType)
      val streamId = "push-java"
      val port = pekko.testkit.SocketUtil.temporaryLocalPort()
      val rejected = new AtomicBoolean(false)

      withConsumer(port) { consumer =>
        val destination = consumerdsl.EventProducerPushDestination
          .create(streamId, java.util.List.of(), consumer.system)
          .withInterceptor { (_, metadata) =>
            if (metadata.getText("secret").orElse("") == "password")
              java.util.concurrent.CompletableFuture.completedFuture(Done)
            else {
              rejected.set(true)
              throw new GrpcServiceException(Status.UNAUTHENTICATED)
            }
          }
          .withTransformationForOrigin((origin, _) =>
            consumerdsl.Transformation.identity
              .registerMapper(classOf[String], (event: String) => java.util.Optional.of(s"$event from $origin")))
        val javaHandler = consumerdsl.EventProducerPushDestination.grpcServiceHandler(destination, consumer.system)
        consumer.bind((request: HttpRequest) => javaHandler(request).asScala.mapTo[HttpResponse])
        val probe = consumer.spawnProjection("push-java-consumer", entityType)
        persist(pid, "a", "b")

        def push(name: String, secret: String) =
          spawnPush(
            name,
            entityType,
            producerdsl.EventProducerPush
              .create[String](
                "producer-1",
                new producerdsl.EventProducerSource(
                  entityType,
                  streamId,
                  producerdsl.Transformation.identity,
                  EventProducerSettings(system)),
                new pekko.grpc.javadsl.MetadataBuilder().addText("secret", secret).build(),
                clientSettings(port))
              .handler(system)
              .asScala
              .mapMaterializedValue(_ => NotUsed))

        val unauthorized = push("push-java-unauthorized", "guess")
        eventually(longTimeout)(rejected.get shouldBe true)
        stopProjection(unauthorized)
        stored(pid.id) shouldBe Nil

        val authorized = push("push-java-producer", "password")
        probe.receiveMessages(2, 30.seconds) shouldBe
        Seq(Processed(pid.id, 1, "a from producer-1"), Processed(pid.id, 2, "b from producer-1"))
        stopProjection(authorized)
      }
    }
  }
}
