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

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.ActorTestKit
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.actor.typed.scaladsl.adapter.ClassicActorSystemOps
import pekko.cluster.MemberStatus
import pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import pekko.cluster.sharding.typed.scaladsl.EntityTypeKey
import pekko.cluster.typed.Cluster
import pekko.cluster.typed.Join
import pekko.grpc.GrpcClientSettings
import pekko.http.scaladsl.Http
import pekko.http.scaladsl.model.HttpRequest
import pekko.http.scaladsl.model.HttpResponse
import pekko.persistence.typed.ReplicaId
import pekko.projection.grpc.TestContainerConf
import pekko.projection.grpc.TestDbLifecycle
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.producer.scaladsl.EventProducer
import pekko.projection.grpc.replication.scaladsl.Replica
import pekko.projection.grpc.replication.scaladsl.Replication
import pekko.projection.grpc.replication.scaladsl.ReplicationSettings
import pekko.projection.r2dbc.R2dbcProjectionSettings
import pekko.projection.r2dbc.scaladsl.R2dbcReplication
import pekko.testkit.SocketUtil

import org.scalatest.BeforeAndAfterAll
import org.scalatest.wordspec.AnyWordSpecLike

import org.slf4j.LoggerFactory

object EdgeReplicationIntegrationSpec {

  // The cloud replicas are connected to each other and accept edge replication. The edge replicas only connect to
  // CloudA, which can't connect to them. The cloud replicas don't know the edge replicas up front.
  private[replication] val CloudA = ReplicaId("DCA")
  private[replication] val CloudB = ReplicaId("DCB")
  private[replication] val EdgeC = ReplicaId("DCC")
  private[replication] val EdgeD = ReplicaId("DCD")

  private[replication] val cloudReplicas = Seq(CloudA, CloudB)
  private[replication] val edgeReplicas = Seq(EdgeC, EdgeD)

  private[replication] def createSystem(specName: String, dc: ReplicaId, testContainerConf: TestContainerConf)
      : ActorSystem[Nothing] =
    pekko.actor
      .ActorSystem(s"$specName${dc.id}", ReplicationIntegrationSpec.config(dc).withFallback(testContainerConf.config))
      .toTyped

  private[replication] type Handler = PartialFunction[HttpRequest, Future[HttpResponse]]
}

/**
 * @param entityTypeNames the replicated entity types. Not the same as in other specs because the journal may be shared.
 */
abstract class EdgeReplicationIntegrationSpecBase(
    specName: String,
    entityTypeNames: Seq[String],
    testContainerConf: TestContainerConf)
    extends ScalaTestWithActorTestKit(
      EdgeReplicationIntegrationSpec.createSystem(specName, EdgeReplicationIntegrationSpec.CloudA, testContainerConf))
    with AnyWordSpecLike
    with TestDbLifecycle
    with BeforeAndAfterAll
    with LogCapturing {
  import EdgeReplicationIntegrationSpec._
  import ReplicationIntegrationSpec.LWWHelloWorld
  implicit val ec: ExecutionContext = system.executionContext

  private val logger = LoggerFactory.getLogger(getClass)
  override def typedSystem: ActorSystem[?] = testKit.system

  protected val entityTypes: Seq[EntityTypeKey[LWWHelloWorld.Command]] =
    entityTypeNames.map(EntityTypeKey[LWWHelloWorld.Command](_))

  private val dcs = cloudReplicas ++ edgeReplicas
  private val testKitPerDc: Map[ReplicaId, ActorTestKit] =
    dcs
      .map(dc => dc -> (if (dc == CloudA) testKit else ActorTestKit(createSystem(specName, dc, testContainerConf))))
      .toMap
  // only the cloud replicas have an endpoint
  private val portPerDc: Map[ReplicaId, Int] =
    cloudReplicas.zip(SocketUtil.temporaryServerAddresses(cloudReplicas.size, "127.0.0.1").map(_.getPort)).toMap

  private def otherReplicas(selfReplicaId: ReplicaId): Set[Replica] = {
    val others = if (cloudReplicas.contains(selfReplicaId)) cloudReplicas.filterNot(_ == selfReplicaId) else Seq(CloudA)
    others
      .map(dc => Replica(dc, 2, GrpcClientSettings.connectToServiceAt("127.0.0.1", portPerDc(dc)).withTls(false)))
      .toSet
  }

  /**
   * The gRPC endpoint of a cloud replica, for all replicated entity types.
   */
  protected def cloudHandler(
      replications: Seq[Replication[LWWHelloWorld.Command]],
      replicaSystem: ActorSystem[?]): Handler

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    // We can share the journal to save a bit of work, because the persistence id contains
    // the dc so is unique (this is ofc completely synthetic, the whole point of replication
    // over grpc is to replicate between different dcs/regions with completely separate databases).
    // The offset tables need to be separate though to not get conflicts on projection names
    testKitPerDc.values.foreach { testKit =>
      val r2dbcProjectionSettings = R2dbcProjectionSettings(testKit.system)
      Await.result(
        r2dbcExecutor.updateOne("beforeAll delete")(
          _.createStatement(s"delete from ${r2dbcProjectionSettings.timestampOffsetTableWithSchema}")),
        10.seconds)
    }
  }

  private def settings(
      entityType: EntityTypeKey[LWWHelloWorld.Command],
      selfReplicaId: ReplicaId,
      replicaSystem: ActorSystem[?]): ReplicationSettings[LWWHelloWorld.Command] =
    ReplicationSettings[LWWHelloWorld.Command](
      entityType.name,
      selfReplicaId,
      EventProducerSettings(replicaSystem),
      otherReplicas(selfReplicaId),
      10.seconds,
      8,
      R2dbcReplication())

  private def startCloudReplica(selfReplicaId: ReplicaId): Future[Http.ServerBinding] = {
    val replicaSystem = testKitPerDc(selfReplicaId).system
    val replications = entityTypes.map { entityType =>
      val replication =
        Replication.grpcReplication(settings(entityType, selfReplicaId, replicaSystem).withEdgeReplication(true))(
          LWWHelloWorld.apply)(replicaSystem)
      replication.eventProducerPushDestination shouldBe defined
      replication
    }
    Http()(replicaSystem)
      .newServerAt("127.0.0.1", portPerDc(selfReplicaId))
      .bind(cloudHandler(replications, replicaSystem))
      .map(_.addToCoordinatedShutdown(3.seconds)(replicaSystem))
  }

  private def startEdgeReplica(selfReplicaId: ReplicaId): Unit = {
    val replicaSystem = testKitPerDc(selfReplicaId).system
    entityTypes.foreach { entityType =>
      val edgeReplication =
        Replication.grpcEdgeReplication(settings(entityType, selfReplicaId, replicaSystem))(LWWHelloWorld.apply)(
          replicaSystem)
      edgeReplication.entityTypeKey shouldBe entityType
    }
  }

  private def setGreeting(
      dc: ReplicaId,
      entityType: EntityTypeKey[LWWHelloWorld.Command],
      entityId: String,
      greeting: String): Future[?] = {
    logger.infoN("Updating greeting for [{}] [{}] from dc [{}]", entityType.name, entityId, dc.id)
    ClusterSharding(testKitPerDc(dc).system)
      .entityRefFor(entityType, entityId)
      .ask(LWWHelloWorld.SetGreeting(greeting, _))
  }

  private def getGreeting(dc: ReplicaId, entityType: EntityTypeKey[LWWHelloWorld.Command], entityId: String): String =
    ClusterSharding(testKitPerDc(dc).system)
      .entityRefFor(entityType, entityId)
      .ask(LWWHelloWorld.Get.apply)
      .futureValue

  "Edge replication over gRPC" should {
    "form one node clusters" in {
      testKitPerDc.values.foreach { testKit =>
        val cluster = Cluster(testKit.system)
        cluster.manager ! Join(cluster.selfMember.address)
        testKit.createTestProbe().awaitAssert {
          cluster.selfMember.status should ===(MemberStatus.Up)
        }
      }
    }

    "start replicas" in {
      Future.sequence(cloudReplicas.map(startCloudReplica)).futureValue
      edgeReplicas.foreach(startEdgeReplica)
    }

    // From the edge to the cloud the events are pushed. Between EdgeC and EdgeD, and between CloudB and the edge,
    // they are replicated via CloudA.
    "replicate writes from each replica to all other replicas" in {
      entityTypes.foreach { entityType =>
        dcs.foreach { dc =>
          val entityId = s"from-${dc.id}"
          // more than one event, so that the sequence numbers of the replicas are not in sync
          (1 to 3).foreach { n =>
            val greeting = s"hello $n from ${dc.id}"
            setGreeting(dc, entityType, entityId, greeting).futureValue
            dcs.foreach { toDc =>
              withClue(s"[${entityType.name}] from ${dc.id} to ${toDc.id}: ") {
                testKit
                  .createTestProbe()
                  .awaitAssert(getGreeting(toDc, entityType, entityId) should ===(greeting), 20.seconds)
              }
            }
          }
        }
      }
    }

    "replicate in both directions between the cloud and the edge" in {
      val entityType = entityTypes.head
      val entityId = "both-directions"
      Seq(CloudA, EdgeC, CloudA, EdgeC).zipWithIndex.foreach {
        case (dc, n) =>
          val greeting = s"hello $n from ${dc.id}"
          setGreeting(dc, entityType, entityId, greeting).futureValue
          dcs.foreach { toDc =>
            withClue(s"from ${dc.id} to ${toDc.id}: ") {
              testKit
                .createTestProbe()
                .awaitAssert(getGreeting(toDc, entityType, entityId) should ===(greeting), 20.seconds)
            }
          }
      }
    }

    "converge after concurrent writes in all replicas" in {
      val entityId = "concurrent"
      entityTypes.foreach { entityType =>
        (1 to 3).foreach { n =>
          Future
            .sequence(dcs.map(dc => setGreeting(dc, entityType, entityId, s"hello $n from ${dc.id}")))
            .futureValue

          testKit
            .createTestProbe()
            .awaitAssert({
                val greetings = dcs.map(getGreeting(_, entityType, entityId)).toSet
                greetings should have size 1
                greetings.head should startWith(s"hello $n ")
              }, 20.seconds)
        }
      }
    }
  }

  protected override def afterAll(): Unit = {
    logger.info("Shutting down all replicas")
    val systems = testKitPerDc.values.map(_.system)
    systems.foreach(_.terminate()) // speed up termination by terminating all at the once
    // and then make sure they are completely shutdown
    systems.foreach(ActorTestKit.shutdown(_))
    super.afterAll()
  }
}

/**
 * One replicated entity type, with the endpoint from `createSingleServiceHandler`.
 */
class EdgeReplicationIntegrationSpec(testContainerConf: TestContainerConf)
    extends EdgeReplicationIntegrationSpecBase(
      "EdgeReplicationIntegrationSpec",
      Seq("hello-world-edge"),
      testContainerConf) {
  import EdgeReplicationIntegrationSpec.Handler
  import ReplicationIntegrationSpec.LWWHelloWorld

  def this() = this(new TestContainerConf)

  override protected def cloudHandler(
      replications: Seq[Replication[LWWHelloWorld.Command]],
      replicaSystem: ActorSystem[?]): Handler =
    replications.head.createSingleServiceHandler()
}

/**
 * Two replicated entity types, with an endpoint that is combined from the event producer sources and the push
 * destinations of both.
 */
class EdgeReplicationMultiIntegrationSpec(testContainerConf: TestContainerConf)
    extends EdgeReplicationIntegrationSpecBase(
      "EdgeReplicationMultiIntegrationSpec",
      Seq("hello-world-edge-multi-1", "hello-world-edge-multi-2"),
      testContainerConf) {
  import EdgeReplicationIntegrationSpec.Handler
  import ReplicationIntegrationSpec.LWWHelloWorld

  def this() = this(new TestContainerConf)

  override protected def cloudHandler(
      replications: Seq[Replication[LWWHelloWorld.Command]],
      replicaSystem: ActorSystem[?]): Handler =
    EventProducer
      .grpcServiceHandler(replications.map(_.eventProducerSource).toSet)(replicaSystem)
      .orElse(
        EventProducerPushDestination.grpcServiceHandler(replications.flatMap(_.eventProducerPushDestination).toSet)(
          replicaSystem))
}
