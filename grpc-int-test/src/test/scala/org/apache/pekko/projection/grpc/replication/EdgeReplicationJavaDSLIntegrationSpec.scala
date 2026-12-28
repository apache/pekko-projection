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

import java.time.Duration

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.ActorTestKit
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.adapter.ClassicActorSystemOps
import pekko.cluster.MemberStatus
import pekko.cluster.sharding.typed.javadsl.ClusterSharding
import pekko.cluster.sharding.typed.javadsl.EntityTypeKey
import pekko.cluster.typed.Cluster
import pekko.cluster.typed.Join
import pekko.grpc.GrpcClientSettings
import pekko.http.javadsl.Http
import pekko.persistence.typed.ReplicaId
import pekko.projection.grpc.TestContainerConf
import pekko.projection.grpc.TestDbLifecycle
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.replication.javadsl.Replica
import pekko.projection.grpc.replication.javadsl.Replication
import pekko.projection.grpc.replication.javadsl.ReplicationSettings
import pekko.projection.r2dbc.R2dbcProjectionSettings
import pekko.projection.r2dbc.javadsl.R2dbcReplication
import pekko.testkit.SocketUtil

import org.scalatest.BeforeAndAfterAll
import org.scalatest.wordspec.AnyWordSpecLike

import org.slf4j.LoggerFactory

object EdgeReplicationJavaDSLIntegrationSpec {
  // The edge replicas connect to the cloud replica, which can't connect to them and doesn't know them up front.
  private[replication] val Cloud = ReplicaId("DCA")
  private[replication] val EdgeB = ReplicaId("DCB")
  private[replication] val EdgeC = ReplicaId("DCC")

  private[replication] def createSystem(dc: ReplicaId, testContainerConf: TestContainerConf): ActorSystem[Nothing] =
    pekko.actor
      .ActorSystem(
        s"EdgeReplicationJavaDSLIntegrationSpec${dc.id}",
        ReplicationJavaDSLIntegrationSpec.config(dc).withFallback(testContainerConf.config))
      .toTyped
}

// A shorter version of EdgeReplicationIntegrationSpec covering the Java DSL for bootstrapping
class EdgeReplicationJavaDSLIntegrationSpec(testContainerConf: TestContainerConf)
    extends ScalaTestWithActorTestKit(
      EdgeReplicationJavaDSLIntegrationSpec
        .createSystem(EdgeReplicationJavaDSLIntegrationSpec.Cloud, testContainerConf))
    with AnyWordSpecLike
    with TestDbLifecycle
    with BeforeAndAfterAll
    with LogCapturing {
  import EdgeReplicationJavaDSLIntegrationSpec._
  import ReplicationJavaDSLIntegrationSpec.LWWHelloWorld

  def this() = this(new TestContainerConf)

  private val logger = LoggerFactory.getLogger(classOf[EdgeReplicationJavaDSLIntegrationSpec])
  override def typedSystem: ActorSystem[?] = testKit.system

  // not the same as in other specs because the journal may be shared
  private val entityTypeName = "hello-world-java-edge"
  private val entityTypeKey = EntityTypeKey.create(classOf[LWWHelloWorld.Command], entityTypeName)

  private val dcs = Seq(Cloud, EdgeB, EdgeC)
  private val testKitPerDc: Map[ReplicaId, ActorTestKit] =
    dcs.map(dc => dc -> (if (dc == Cloud) testKit else ActorTestKit(createSystem(dc, testContainerConf)))).toMap
  private val cloudPort = SocketUtil.temporaryServerAddress("127.0.0.1").getPort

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

  private def settings(selfReplicaId: ReplicaId): ReplicationSettings[LWWHelloWorld.Command] = {
    val replicaSystem = testKitPerDc(selfReplicaId).system
    val otherReplicas: Set[Replica] =
      if (selfReplicaId == Cloud) Set.empty
      else
        Set(
          Replica.create(Cloud, 2, GrpcClientSettings.connectToServiceAt("127.0.0.1", cloudPort).withTls(false)))
    ReplicationSettings.create(
      classOf[LWWHelloWorld.Command],
      entityTypeName,
      selfReplicaId,
      EventProducerSettings.apply(replicaSystem),
      otherReplicas.asJava: java.util.Set[Replica],
      Duration.ofSeconds(10),
      8,
      R2dbcReplication.create(replicaSystem))
  }

  private def setGreeting(dc: ReplicaId, entityId: String, greeting: String): Unit = {
    logger.info("Updating greeting for [{}] from dc [{}]", entityId: Any, dc.id: Any)
    ClusterSharding
      .get(testKitPerDc(dc).system)
      .entityRefFor(entityTypeKey, entityId)
      .ask[pekko.Done](LWWHelloWorld.SetGreeting(greeting, _), Duration.ofSeconds(3))
      .asScala
      .futureValue
  }

  private def getGreeting(dc: ReplicaId, entityId: String): String =
    ClusterSharding
      .get(testKitPerDc(dc).system)
      .entityRefFor(entityTypeKey, entityId)
      .ask[String](LWWHelloWorld.Get(_), Duration.ofSeconds(10))
      .asScala
      .futureValue

  "Edge replication over gRPC with the Java DSL" should {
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
      val cloudReplication =
        Replication.grpcReplication(settings(Cloud).withEdgeReplication(true), LWWHelloWorld.create _, system)
      cloudReplication.eventProducerPushDestination.isPresent shouldBe true
      Http(system)
        .newServerAt("127.0.0.1", cloudPort)
        .bind(cloudReplication.createSingleServiceHandler())
        .asScala
        .futureValue
        .addToCoordinatedShutdown(Duration.ofSeconds(3), system)

      Seq(EdgeB, EdgeC).foreach { dc =>
        val edgeReplication =
          Replication.grpcEdgeReplication(settings(dc), LWWHelloWorld.create _, testKitPerDc(dc).system)
        edgeReplication.entityTypeKey shouldBe entityTypeKey
      }
    }

    // between the edge replicas it is replicated via the cloud replica
    "replicate writes from each replica to all other replicas" in {
      dcs.foreach { dc =>
        val entityId = s"from-${dc.id}"
        (1 to 2).foreach { n =>
          val greeting = s"hello $n from ${dc.id}"
          setGreeting(dc, entityId, greeting)
          dcs.foreach { toDc =>
            withClue(s"from ${dc.id} to ${toDc.id}: ") {
              testKit.createTestProbe().awaitAssert(getGreeting(toDc, entityId) should ===(greeting), 20.seconds)
            }
          }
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
