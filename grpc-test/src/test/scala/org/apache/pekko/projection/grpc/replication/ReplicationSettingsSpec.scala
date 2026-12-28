/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.replication

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.TestException
import pekko.actor.testkit.typed.scaladsl.ActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Behavior
import pekko.actor.typed.scaladsl.Behaviors
import pekko.cluster.typed.Cluster
import pekko.cluster.typed.Join
import pekko.grpc.GrpcClientSettings
import pekko.grpc.GrpcServiceException
import pekko.grpc.scaladsl.MetadataBuilder
import pekko.grpc.javadsl.{ MetadataBuilder => JMetadataBuilder }
import pekko.japi.function.{ Function => JFunction }
import pekko.persistence.query.NoOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.ReplicaId
import pekko.projection.ProjectionId
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.replication.javadsl.{ Replica => JReplica }
import pekko.projection.grpc.replication.javadsl.{ ReplicatedBehaviors => JReplicatedBehaviors }
import pekko.projection.grpc.replication.javadsl.{ Replication => JReplication }
import pekko.projection.grpc.replication.scaladsl.Replica
import pekko.projection.grpc.replication.scaladsl.ReplicatedBehaviors
import pekko.projection.grpc.replication.scaladsl.Replication
import pekko.projection.grpc.replication.scaladsl.ReplicationProjectionProvider
import pekko.projection.grpc.replication.scaladsl.ReplicationSettings
import pekko.projection.grpc.replication.javadsl.{ ReplicationSettings => JReplicationSettings }
import pekko.projection.grpc.replication.javadsl.{ ReplicationProjectionProvider => JReplicationProjectionProvider }
import com.typesafe.config.ConfigFactory
import io.grpc.Status
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.time.Duration
import java.util.Collections
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Predicate

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.jdk.OptionConverters._

class ReplicationSettingsSpec extends AnyWordSpec with Matchers {

  trait MyCommand

  "The ReplicationSettings" should {
    "Parse from config" in {
      implicit val system: ActorSystem[Unit] = ActorSystem[Unit](
        Behaviors.empty[Unit],
        "parse-test",
        ConfigFactory.parseString("""
         // #config
         my-replicated-entity {
           # which of the replicas this node belongs to, should be the same
           # across the nodes of each replica Pekko cluster.
           self-replica-id = dca
           # Pick it up from an environment variable to re-use the same config
           # without changes across replicas
            self-replica-id = SELF_REPLICA_PLACEHOLDER
           # max number of parallel in-flight (sent over sharding) entity updates
           # per consumer/projection
           parallel-updates = 8
           # Fail the replication stream (and restart with backoff) if completing
           # the write of a replicated event reaching the cluster takes more time
           # than this.
           entity-event-replication-timeout = 10s
           replicas: [
             {
               # Unique identifier of the replica/datacenter, is stored in the events
               # and cannot be changed after events have been persisted.
               replica-id = "dca"
               # Number of replication streams/projections to start to consume events
               # from this replica
               number-of-consumers = 4
               # Pekko gRPC client config block for how to reach this replica
               # from the other replicas, note that binding the server/publishing
               # endpoint of each replica is done separately, in code.
               grpc.client {
                 host = "dca.example.com"
                 port = 8443
                 use-tls = true
               }
             },
             {
               replica-id = "dcb"
               number-of-consumers = 4
               # Optional - only run replication stream consumers for events from the
               # remote replica on nodes with this role
               consumers-on-cluster-role = dcb-consumer
               grpc.client {
                 host = "dcb.example.com"
                 port = 8444
               }
             },
             {
               replica-id = "dcc"
               number-of-consumers = 4
               grpc.client {
                 host = "dcc.example.com"
                 port = 8445
               }
             }
           ]
         }
         // #config
          """.replace("SELF_REPLICA_PLACEHOLDER", "$" + "{?SELF_REPLICA}")).resolve())

      try {
        val settings = ReplicationSettings[MyCommand](
          "my-replicated-entity",
          // never actually used, just passed along
          null: ReplicationProjectionProvider)
        settings.streamId should ===("my-replicated-entity")
        settings.entityEventReplicationTimeout should ===(10.seconds)
        settings.selfReplicaId.id should ===("dca")
        settings.otherReplicas.map(_.replicaId.id) should ===(Set("dcb", "dcc"))
        settings.otherReplicas.forall(_.numberOfConsumers === 4) should ===(true)
        settings.parallelUpdates should ===(8)
        // edge replication defaults
        settings.acceptEdgeReplication should ===(false)
        settings.edgeReplicationDeliveryRetries should ===(3)
        settings.edgeReplicationDeliveryMinBackoff should ===(250.millis)
        settings.edgeReplicationDeliveryMaxBackoff should ===(5.seconds)

        val replicaB = settings.otherReplicas.find(_.replicaId.id == "dcb").get
        replicaB.grpcClientSettings.defaultPort should ===(8444)
        replicaB.grpcClientSettings.serviceName should ===("dcb.example.com")
        replicaB.consumersOnClusterRole should ===(Some("dcb-consumer"))

        // And Java DSL
        val javaSettings = JReplicationSettings.create(
          classOf[MyCommand],
          "my-replicated-entity",
          // never actually used, just passed along
          null: JReplicationProjectionProvider,
          system)

        val converted = javaSettings.toScala
        converted.selfReplicaId should ===(settings.selfReplicaId)
        converted.streamId should ===(settings.streamId)

        converted.otherReplicas.foreach { replica =>
          val scalaReplica = settings.otherReplicas.find(_.replicaId == replica.replicaId).get
          replica.consumersOnClusterRole should ===(scalaReplica.consumersOnClusterRole)
          replica.numberOfConsumers should ===(scalaReplica.numberOfConsumers)
          // no equals on GrpcClientSettings
          replica.grpcClientSettings.serviceName === (scalaReplica.grpcClientSettings.serviceName)
          replica.grpcClientSettings.defaultPort === (scalaReplica.grpcClientSettings.defaultPort)
          replica.grpcClientSettings.useTls === (scalaReplica.grpcClientSettings.useTls)
        }

        converted.entityEventReplicationTimeout should ===(settings.entityEventReplicationTimeout)
        converted.entityTypeKey === (settings.entityTypeKey)
        converted.eventProducerInterceptor === (settings.eventProducerInterceptor)
        converted.projectionProvider === (settings.projectionProvider)
        converted.parallelUpdates === (settings.parallelUpdates)
        javaSettings.acceptEdgeReplication should ===(false)
        converted.acceptEdgeReplication should ===(false)
        converted.edgeReplicationDeliveryRetries should ===(3)
        converted.edgeReplicationDeliveryMinBackoff should ===(250.millis)
        converted.edgeReplicationDeliveryMaxBackoff should ===(5.seconds)

      } finally {
        ActorTestKit.shutdown(system)
      }
    }
  }

  "The Java Replica" should {
    "expose additional query request metadata as Java metadata" in {
      val kit = ActorTestKit("java-replica-metadata")
      try {
        val replica = JReplica.create(
          ReplicaId("remote"),
          2,
          GrpcClientSettings.connectToServiceAt("127.0.0.1", 1)(kit.system))
        replica.getAdditionalQueryRequestMetadata shouldBe Optional.empty()

        val withMetadata =
          replica.withAdditionalQueryRequestMetadata(new JMetadataBuilder().addText("x-token", "secret").build())
        val metadata: pekko.grpc.javadsl.Metadata = withMetadata.getAdditionalQueryRequestMetadata.get
        metadata.getText("x-token") shouldBe Optional.of("secret")
        // the Scala view of the same replica still sees the metadata
        withMetadata.toScala.additionalQueryRequestMetadata.flatMap(_.getText("x-token")) shouldBe Some("secret")
      } finally {
        kit.shutdownTestKit()
      }
    }
  }

  "Java gRPC Replication" should {
    "retain the live producer predicate when adapting the producer source" in {
      val kit = ActorTestKit(
        "java-replication-producer-filter",
        ConfigFactory.parseString("""
          pekko.actor.provider = cluster
          pekko.cluster.jmx.enabled = off
          pekko.remote.artery.canonical.hostname = "127.0.0.1"
          pekko.remote.artery.canonical.port = 0
        """))
      try {
        val entityType = "producer-filter"
        val settings = JReplicationSettings.create(
          classOf[MyCommand],
          entityType,
          ReplicaId("local"),
          EventProducerSettings(kit.system),
          Collections.emptySet[JReplica](),
          Duration.ofSeconds(1),
          1,
          (_, _, _, _) => throw new AssertionError("No other replicas"))
        val behaviorFactory: JFunction[JReplicatedBehaviors[MyCommand, String, Unit], Behavior[MyCommand]] =
          _ => Behaviors.empty[MyCommand]
        val filter: Predicate[EventEnvelope[String]] = _.event == "include"
        val replication = JReplication.grpcReplication(settings, filter, behaviorFactory, kit.system)

        def envelope(event: String): EventEnvelope[Any] =
          EventEnvelope(NoOffset, s"$entityType|entity", 1L, event, 0L, entityType, 0)
        val included = envelope("include")
        val excluded = envelope("exclude")
        val producerSource = replication.eventProducerSource
        producerSource.producerFilter.test(included) shouldBe true
        producerSource.producerFilter.test(excluded) shouldBe false
        // The Java service factory converts sources back to Scala before building the stream.
        val serviceSource = producerSource.asScala
        serviceSource.producerFilter(included) shouldBe true
        serviceSource.producerFilter(excluded) shouldBe false
        // The filter that indirect replication relies on must not be lost either.
        serviceSource.replicatedEventOriginFilter shouldBe defined
        producerSource
          .withProducerFilter(filter)
          .asScala
          .replicatedEventOriginFilter shouldBe serviceSource.replicatedEventOriginFilter
      } finally {
        kit.shutdownTestKit()
      }
    }
  }

  "gRPC Replication" should {
    "start the consumers when entity type and replica ids are not valid actor names" in {
      val kit = ActorTestKit(
        "replication-actor-names",
        ConfigFactory.parseString("""
          pekko.actor.provider = cluster
          pekko.cluster.jmx.enabled = off
          pekko.remote.artery.canonical.hostname = "127.0.0.1"
          pekko.remote.artery.canonical.port = 0
        """))
      try {
        implicit val system: ActorSystem[?] = kit.system
        val cluster = Cluster(system)
        cluster.manager ! Join(cluster.selfMember.address)

        val startedProjections = kit.createTestProbe[ProjectionId]()
        val projectionProvider: ReplicationProjectionProvider = (projectionId, _, _, _) => {
          startedProjections.ref ! projectionId
          throw new TestException("The projection is not run in this test")
        }
        val settings = ReplicationSettings[MyCommand](
          "shopping cart/v1",
          ReplicaId("eu/west 1"),
          EventProducerSettings(system),
          Set(
            Replica(
              ReplicaId("us/east 1"),
              1,
              GrpcClientSettings.connectToServiceAt("127.0.0.1", 1).withTls(false))),
          1.second,
          1,
          projectionProvider)

        Replication.grpcReplication[MyCommand, String, Unit](settings)(_ => Behaviors.empty[MyCommand])

        // only the actor names are encoded, the offsets are stored with the original projection name
        startedProjections.receiveMessage(20.seconds).name shouldBe "RES_shopping cart/v1_eu/west 1_us/east 1"
      } finally {
        kit.shutdownTestKit()
      }
    }
  }

  "The filters in ReplicationSettings" should {
    val clusterConfig = ConfigFactory.parseString("""
      pekko.actor.provider = cluster
      pekko.cluster.jmx.enabled = off
      pekko.remote.artery.canonical.hostname = "127.0.0.1"
      pekko.remote.artery.canonical.port = 0
    """)

    def envelope(entityType: String, event: String, tags: Set[String] = Set.empty): EventEnvelope[Any] =
      new EventEnvelope[Any](
        NoOffset,
        s"$entityType|entity",
        1L,
        Some(event),
        0L,
        None,
        entityType,
        0,
        filtered = false,
        source = "",
        tags = tags)

    val noProjection: ReplicationProjectionProvider =
      (_, _, _, _) => throw new AssertionError("The projection is not started in this test")

    def scalaSettings(entityType: String, replicas: Set[Replica])(
        implicit system: ActorSystem[?]): ReplicationSettings[MyCommand] =
      ReplicationSettings[MyCommand](
        entityType,
        ReplicaId("local"),
        EventProducerSettings(system).withTopicTagPrefix("area:"),
        replicas,
        1.second,
        1,
        noProjection)

    def javaSettings(entityType: String, replicas: java.util.Set[JReplica])(
        implicit system: ActorSystem[?]): JReplicationSettings[MyCommand] =
      JReplicationSettings.create(
        classOf[MyCommand],
        entityType,
        ReplicaId("local"),
        EventProducerSettings(system).withTopicTagPrefix("area:"),
        replicas,
        Duration.ofSeconds(1),
        1,
        (_, _, _, _) => throw new AssertionError("The projection is not started in this test"))

    val scalaBehaviorFactory: ReplicatedBehaviors[MyCommand, String, Unit] => Behavior[MyCommand] =
      _ => Behaviors.empty[MyCommand]
    val javaBehaviorFactory: JFunction[JReplicatedBehaviors[MyCommand, String, Unit], Behavior[MyCommand]] =
      _ => Behaviors.empty[MyCommand]

    "be used as the producer filter of the replication" in {
      val kit = ActorTestKit("replication-settings-producer-filter", clusterConfig)
      try {
        implicit val system: ActorSystem[?] = kit.system

        val predicateType = "settings-predicate"
        val byPredicate = Replication.grpcReplication[MyCommand, String, Unit](
          scalaSettings(predicateType, Set.empty).withProducerFilter[String](_.event == "include"))(
          scalaBehaviorFactory)
        byPredicate.eventProducerSource.producerFilter(envelope(predicateType, "include")) shouldBe true
        byPredicate.eventProducerSource.producerFilter(envelope(predicateType, "exclude")) shouldBe false

        val topicType = "settings-topic"
        val byTopic = Replication.grpcReplication[MyCommand, String, Unit](
          scalaSettings(topicType, Set.empty).withProducerFilterTopicExpression("site/+/cart"))(scalaBehaviorFactory)
        val topicFilter = byTopic.eventProducerSource.producerFilter
        topicFilter(envelope(topicType, "a", Set("area:site/east/cart"))) shouldBe true
        topicFilter(envelope(topicType, "b", Set("area:site/east/order"))) shouldBe false
        // the topic tag prefix of the event producer settings is used
        topicFilter(envelope(topicType, "c", Set("t:site/east/cart"))) shouldBe false
        topicFilter(envelope(topicType, "d")) shouldBe false

        // the filter parameter is the same as the filter in the settings, and replaces it
        val parameterType = "settings-parameter"
        val byParameter = Replication.grpcReplication[MyCommand, String, Unit](
          scalaSettings(parameterType, Set.empty).withProducerFilterTopicExpression("site/#"),
          (env: EventEnvelope[String]) => env.event == "include")(scalaBehaviorFactory)
        byParameter.eventProducerSource.producerFilter(envelope(parameterType, "include")) shouldBe true
        byParameter.eventProducerSource
          .producerFilter(envelope(parameterType, "exclude", Set("area:site/east"))) shouldBe false

        intercept[IllegalArgumentException] {
          scalaSettings("invalid-topic", Set.empty).withProducerFilterTopicExpression("site/#/cart")
        }
      } finally {
        kit.shutdownTestKit()
      }
    }

    "be used as the producer filter of the Java replication" in {
      val kit = ActorTestKit("java-replication-settings-producer-filter", clusterConfig)
      try {
        implicit val system: ActorSystem[?] = kit.system

        val predicateType = "java-settings-predicate"
        // a predicate of a supertype is accepted
        val predicate: Predicate[AnyRef] = {
          case env: EventEnvelope[?] => env.event == "include"
          case _                     => false
        }
        val byPredicate = JReplication.grpcReplication(
          javaSettings(predicateType, Collections.emptySet[JReplica]()).withProducerFilter[String](predicate),
          javaBehaviorFactory,
          system)
        val predicateSource = byPredicate.eventProducerSource.asScala
        predicateSource.producerFilter(envelope(predicateType, "include")) shouldBe true
        predicateSource.producerFilter(envelope(predicateType, "exclude")) shouldBe false

        val topicType = "java-settings-topic"
        val byTopic = JReplication.grpcReplication(
          javaSettings(topicType, Collections.emptySet[JReplica]()).withProducerFilterTopicExpression("site/#"),
          javaBehaviorFactory,
          system)
        val topicSource = byTopic.eventProducerSource.asScala
        topicSource.producerFilter(envelope(topicType, "a", Set("area:site/east/cart"))) shouldBe true
        topicSource.producerFilter(envelope(topicType, "b", Set("area:other"))) shouldBe false
        topicSource.producerFilter(envelope(topicType, "c", Set("t:site/east/cart"))) shouldBe false
      } finally {
        kit.shutdownTestKit()
      }
    }

    "set the initial consumer filter when the replication is started" in {
      val kit = ActorTestKit("replication-settings-initial-consumer-filter", clusterConfig)
      try {
        implicit val system: ActorSystem[?] = kit.system
        val clientSettings = GrpcClientSettings.connectToServiceAt("127.0.0.1", 1).withTls(false)
        val currentFilter = kit.createTestProbe[ConsumerFilter.CurrentFilter]()
        val criteria =
          Vector(ConsumerFilter.excludeAll, ConsumerFilter.IncludeTopics(Set("site/east/#")))

        val scalaType = "initial-consumer-filter"
        val noFilterYet = scalaSettings(scalaType, Set(Replica(ReplicaId("other"), 1, clientSettings)))
        noFilterYet.initialConsumerFilter shouldBe empty
        Replication.grpcReplication[MyCommand, String, Unit](noFilterYet.withInitialConsumerFilter(criteria))(
          scalaBehaviorFactory)
        ConsumerFilter(system).ref ! ConsumerFilter.GetFilter(scalaType, currentFilter.ref)
        currentFilter.receiveMessage().criteria should contain theSameElementsAs criteria

        val javaType = "java-initial-consumer-filter"
        // a list of a criteria subtype is accepted
        val topics: java.util.List[ConsumerFilter.IncludeTopics] =
          Collections.singletonList(ConsumerFilter.IncludeTopics(Set("site/west/#")))
        JReplication.grpcReplication(
          javaSettings(javaType, Collections.singleton(JReplica.create(ReplicaId("other"), 1, clientSettings)))
            .withInitialConsumerFilter(topics),
          javaBehaviorFactory,
          system)
        ConsumerFilter(system).ref ! ConsumerFilter.GetFilter(javaType, currentFilter.ref)
        currentFilter.receiveMessage().criteria shouldBe Seq(ConsumerFilter.IncludeTopics(Set("site/west/#")))
      } finally {
        kit.shutdownTestKit()
      }
    }

    "read the edge replication settings from config" in {
      val kit = ActorTestKit(
        "replication-settings-edge-config",
        ConfigFactory.parseString("""
          pekko.projection.grpc.replication {
            accept-edge-replication = on
            edge-replication-delivery-retries = 7
            edge-replication-delivery-min-backoff = 100 ms
            edge-replication-delivery-max-backoff = 2 s
          }
          edge-config-entity {
            self-replica-id = cloud
            parallel-updates = 1
            entity-event-replication-timeout = 1s
            replicas: [ { replica-id = "cloud", number-of-consumers = 1, grpc.client { host = "127.0.0.1", port = 1 } } ]
          }
        """))
      try {
        implicit val system: ActorSystem[?] = kit.system
        val settings = ReplicationSettings[MyCommand]("edge-config-entity", null: ReplicationProjectionProvider)
        settings.acceptEdgeReplication shouldBe true
        settings.edgeReplicationDeliveryRetries shouldBe 7
        settings.edgeReplicationDeliveryMinBackoff shouldBe 100.millis
        settings.edgeReplicationDeliveryMaxBackoff shouldBe 2.seconds
        settings.withEdgeReplication(false).acceptEdgeReplication shouldBe false

        val fromJava = JReplicationSettings
          .create(classOf[MyCommand], "edge-config-entity", null: JReplicationProjectionProvider, system)
        fromJava.acceptEdgeReplication shouldBe true
        fromJava.edgeReplicationDeliveryRetries shouldBe 7
        fromJava.edgeReplicationDeliveryMinBackoff shouldBe Duration.ofMillis(100)
        fromJava.edgeReplicationDeliveryMaxBackoff shouldBe Duration.ofSeconds(2)
        val converted = fromJava
          .withEdgeReplicationDeliveryRetries(9)
          .withEdgeReplicationDeliveryMinBackoff(Duration.ofMillis(300))
          .withEdgeReplicationDeliveryMaxBackoff(Duration.ofSeconds(4))
          .toScala
        converted.acceptEdgeReplication shouldBe true
        converted.edgeReplicationDeliveryRetries shouldBe 9
        converted.edgeReplicationDeliveryMinBackoff shouldBe 300.millis
        converted.edgeReplicationDeliveryMaxBackoff shouldBe 4.seconds
      } finally {
        kit.shutdownTestKit()
      }
    }

    "add a push destination to the replication when edge replication is accepted" in {
      val kit = ActorTestKit("replication-settings-accept-edge", clusterConfig)
      try {
        implicit val system: ActorSystem[?] = kit.system

        val scalaType = "accept-edge"
        scalaSettings(scalaType, Set.empty).acceptEdgeReplication shouldBe false
        Replication
          .grpcReplication[MyCommand, String, Unit](scalaSettings("no-edge", Set.empty))(scalaBehaviorFactory)
          .eventProducerPushDestination shouldBe empty
        val accepting = Replication.grpcReplication[MyCommand, String, Unit](
          scalaSettings(scalaType, Set.empty)
            .withEdgeReplication(true)
            .withEdgeReplicationDeliveryRetries(5)
            .withEdgeReplicationDeliveryMinBackoff(100.millis)
            .withEdgeReplicationDeliveryMaxBackoff(1.second))(scalaBehaviorFactory)
        val destination = accepting.eventProducerPushDestination.get
        destination.acceptedStreamId shouldBe scalaType
        val destinationSettings = destination.replicationSettings.get
        destinationSettings.selfReplicaId shouldBe ReplicaId("local")
        destinationSettings.edgeReplicationDeliveryRetries shouldBe 5
        destinationSettings.edgeReplicationDeliveryMinBackoff shouldBe 100.millis
        destinationSettings.edgeReplicationDeliveryMaxBackoff shouldBe 1.second

        val javaType = "java-accept-edge"
        JReplication
          .grpcReplication(javaSettings("java-no-edge", Collections.emptySet[JReplica]()), javaBehaviorFactory, system)
          .eventProducerPushDestination shouldBe Optional.empty()
        val javaAccepting = JReplication.grpcReplication(
          javaSettings(javaType, Collections.emptySet[JReplica]()).withEdgeReplication(true),
          javaBehaviorFactory,
          system)
        val javaDestination = javaAccepting.eventProducerPushDestination.get
        javaDestination.acceptedStreamId shouldBe javaType
        javaDestination.asScala.replicationSettings.map(_.streamId) shouldBe Some(javaType)
      } finally {
        kit.shutdownTestKit()
      }
    }

    "use the event producer interceptor for the push destination of edge replication" in {
      val kit = ActorTestKit("replication-settings-edge-interceptor", clusterConfig)
      try {
        implicit val system: ActorSystem[?] = kit.system
        val allowed = new MetadataBuilder().addText("x-token", "secret").build()
        val denied = new MetadataBuilder().addText("x-token", "wrong").build()
        def authenticate(token: Option[String]): Unit =
          if (!token.contains("secret")) throw new GrpcServiceException(Status.UNAUTHENTICATED)

        val scalaType = "edge-interceptor"
        Replication
          .grpcReplication[MyCommand, String, Unit](
            scalaSettings("edge-no-interceptor", Set.empty).withEdgeReplication(true))(scalaBehaviorFactory)
          .eventProducerPushDestination
          .get
          .interceptor shouldBe empty
        val scalaIntercepted = new AtomicReference[String]
        val interceptor = Replication
          .grpcReplication[MyCommand, String, Unit](
            scalaSettings(scalaType, Set.empty)
              .withEdgeReplication(true)
              .withEventProducerInterceptor { (streamId, metadata) =>
                scalaIntercepted.set(streamId)
                authenticate(metadata.getText("x-token"))
                Future.successful(Done)
              })(scalaBehaviorFactory)
          .eventProducerPushDestination
          .get
          .interceptor
          .get
        Await.result(interceptor.intercept(scalaType, allowed), 3.seconds) shouldBe Done
        scalaIntercepted.get shouldBe scalaType
        intercept[GrpcServiceException] {
          Await.result(interceptor.intercept(scalaType, denied), 3.seconds)
        }.status.getCode shouldBe Status.Code.UNAUTHENTICATED

        // the Java Replication creates its handler from the Java destination
        val javaType = "java-edge-interceptor"
        val javaIntercepted = new AtomicReference[String]
        val javaInterceptor = JReplication
          .grpcReplication(
            javaSettings(javaType, Collections.emptySet[JReplica]())
              .withEdgeReplication(true)
              .withEventProducerInterceptor { (streamId, metadata) =>
                javaIntercepted.set(streamId)
                authenticate(metadata.getText("x-token").toScala)
                CompletableFuture.completedFuture(Done)
              },
            javaBehaviorFactory,
            system)
          .eventProducerPushDestination
          .get
          .asScala
          .interceptor
          .get
        Await.result(javaInterceptor.intercept(javaType, allowed), 3.seconds) shouldBe Done
        javaIntercepted.get shouldBe javaType
        intercept[GrpcServiceException] {
          Await.result(javaInterceptor.intercept(javaType, denied), 3.seconds)
        }.status.getCode shouldBe Status.Code.UNAUTHENTICATED
      } finally {
        kit.shutdownTestKit()
      }
    }
  }
}
