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
import pekko.persistence.typed.ReplicaId
import pekko.projection.grpc.TestContainerConf
import pekko.projection.grpc.TestDbLifecycle
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.replication.scaladsl.Replica
import pekko.projection.grpc.replication.scaladsl.Replication
import pekko.projection.grpc.replication.scaladsl.ReplicationSettings
import pekko.projection.r2dbc.R2dbcProjectionSettings
import pekko.projection.r2dbc.scaladsl.R2dbcReplication
import pekko.testkit.SocketUtil
import org.scalatest.BeforeAndAfterAll
import org.scalatest.wordspec.AnyWordSpecLike
import org.slf4j.LoggerFactory

object IndirectReplicationIntegrationSpec {
  import ReplicationIntegrationSpec.LWWHelloWorld

  // DCA and DCB are connected to all replicas. DCC and DCD are only connected to DCA.
  private val DCA = ReplicaId("DCA")
  private val DCB = ReplicaId("DCB")
  private val DCC = ReplicaId("DCC")
  private val DCD = ReplicaId("DCD")

  // not the same as in ReplicationIntegrationSpec because the journal may be shared
  private val EntityType = EntityTypeKey[LWWHelloWorld.Command]("hello-world-indirect")

  private def createSystem(dc: ReplicaId, testContainerConf: TestContainerConf): ActorSystem[Nothing] =
    pekko.actor
      .ActorSystem(
        s"IndirectReplicationIntegrationSpec${dc.id}",
        ReplicationIntegrationSpec.config(dc).withFallback(testContainerConf.config))
      .toTyped
}

class IndirectReplicationIntegrationSpec(testContainerConf: TestContainerConf)
    extends ScalaTestWithActorTestKit(
      IndirectReplicationIntegrationSpec.createSystem(IndirectReplicationIntegrationSpec.DCA, testContainerConf))
    with AnyWordSpecLike
    with TestDbLifecycle
    with BeforeAndAfterAll
    with LogCapturing {
  import IndirectReplicationIntegrationSpec._
  import ReplicationIntegrationSpec.LWWHelloWorld
  implicit val ec: ExecutionContext = system.executionContext

  def this() = this(new TestContainerConf)

  private val logger = LoggerFactory.getLogger(classOf[IndirectReplicationIntegrationSpec])
  override def typedSystem: ActorSystem[?] = testKit.system

  private val dcs = Seq(DCA, DCB, DCC, DCD)
  private val testKitPerDc: Map[ReplicaId, ActorTestKit] =
    dcs.map(dc => dc -> (if (dc == DCA) testKit else ActorTestKit(createSystem(dc, testContainerConf)))).toMap
  private val portPerDc: Map[ReplicaId, Int] =
    dcs.zip(SocketUtil.temporaryServerAddresses(dcs.size, "127.0.0.1").map(_.getPort)).toMap

  private def otherReplicas(selfReplicaId: ReplicaId): Set[Replica] = {
    val others = if (selfReplicaId == DCA || selfReplicaId == DCB) dcs.filterNot(_ == selfReplicaId) else Seq(DCA)
    others
      .map(dc => Replica(dc, 2, GrpcClientSettings.connectToServiceAt("127.0.0.1", portPerDc(dc)).withTls(false)))
      .toSet
  }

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

  private def startReplica(replicaSystem: ActorSystem[?], selfReplicaId: ReplicaId)
      : Replication[LWWHelloWorld.Command] = {
    val settings = ReplicationSettings[LWWHelloWorld.Command](
      EntityType.name,
      selfReplicaId,
      EventProducerSettings(replicaSystem),
      otherReplicas(selfReplicaId),
      10.seconds,
      8,
      R2dbcReplication())
    Replication.grpcReplication(settings)(LWWHelloWorld.apply)(replicaSystem)
  }

  private def setGreeting(dc: ReplicaId, entityId: String, greeting: String): Future[?] = {
    logger.infoN("Updating greeting for [{}] from dc [{}]", entityId, dc.id)
    ClusterSharding(testKitPerDc(dc).system)
      .entityRefFor(EntityType, entityId)
      .ask(LWWHelloWorld.SetGreeting(greeting, _))
  }

  private def getGreeting(dc: ReplicaId, entityId: String): String =
    ClusterSharding(testKitPerDc(dc).system)
      .entityRefFor(EntityType, entityId)
      .ask(LWWHelloWorld.Get.apply)
      .futureValue

  "Indirect replication over gRPC" should {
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
      Future
        .sequence(dcs.map { dc =>
          val replicaSystem = testKitPerDc(dc).system
          val started = startReplica(replicaSystem, dc)
          Http()(replicaSystem)
            .newServerAt("127.0.0.1", portPerDc(dc))
            .bind(started.createSingleServiceHandler())
            .map(_.addToCoordinatedShutdown(3.seconds)(replicaSystem))
        })
        .futureValue
    }

    // from DCB to DCC and DCD, from DCC to DCD, and from DCD to DCC it is only replicated via DCA
    "replicate writes from each dc to all other dcs" in {
      dcs.foreach { dc =>
        val entityId = s"from-${dc.id}"
        // more than one event, so that the sequence numbers of the replicas are not in sync
        (1 to 3).foreach { n =>
          val greeting = s"hello $n from ${dc.id}"
          setGreeting(dc, entityId, greeting).futureValue
          dcs.foreach { toDc =>
            withClue(s"from ${dc.id} to ${toDc.id}: ") {
              testKit.createTestProbe().awaitAssert(getGreeting(toDc, entityId) should ===(greeting), 20.seconds)
            }
          }
        }
      }
    }

    "converge after concurrent writes in all dcs" in {
      val entityId = "concurrent"
      (1 to 3).foreach { n =>
        Future.sequence(dcs.map(dc => setGreeting(dc, entityId, s"hello $n from ${dc.id}"))).futureValue

        testKit
          .createTestProbe()
          .awaitAssert({
              val greetings = dcs.map(getGreeting(_, entityId)).toSet
              greetings should have size 1
              greetings.head should startWith(s"hello $n ")
            }, 20.seconds)
      }
    }
  }

  protected override def afterAll(): Unit = {
    logger.info("Shutting down all DCs")
    val systems = testKitPerDc.values.map(_.system)
    systems.foreach(_.terminate()) // speed up termination by terminating all at the once
    // and then make sure they are completely shutdown
    systems.foreach(ActorTestKit.shutdown(_))
    super.afterAll()
  }
}
