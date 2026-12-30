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

package org.apache.pekko.projection.grpc.replication

import java.nio.ByteBuffer
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CompletableFuture

import scala.concurrent.Future
import scala.concurrent.duration._
import scala.jdk.FutureConverters._

import io.grpc.Status

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.Behavior
import pekko.actor.typed.scaladsl.Behaviors
import pekko.grpc.GrpcServiceException
import pekko.http.scaladsl.model.AttributeKeys
import pekko.http.scaladsl.model.ContentType
import pekko.http.scaladsl.model.HttpEntity
import pekko.http.scaladsl.model.HttpMethods
import pekko.http.scaladsl.model.HttpRequest
import pekko.http.scaladsl.model.HttpResponse
import pekko.http.scaladsl.model.MediaType
import pekko.http.scaladsl.model.headers.RawHeader
import pekko.japi.function.{ Function => JFunction }
import pekko.persistence.typed.ReplicaId
import pekko.projection.grpc.internal.proto.EventProducerService
import pekko.projection.grpc.internal.proto.EventTimestampRequest
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.producer.SnapshotProducerSpec
import pekko.projection.grpc.replication.javadsl.{ Replica => JReplica }
import pekko.projection.grpc.replication.javadsl.{ ReplicatedBehaviors => JReplicatedBehaviors }
import pekko.projection.grpc.replication.javadsl.{ Replication => JReplication }
import pekko.projection.grpc.replication.javadsl.{ ReplicationSettings => JReplicationSettings }
import pekko.projection.grpc.replication.scaladsl.Replica
import pekko.projection.grpc.replication.scaladsl.ReplicatedBehaviors
import pekko.projection.grpc.replication.scaladsl.Replication
import pekko.projection.grpc.replication.scaladsl.ReplicationProjectionProvider
import pekko.projection.grpc.replication.scaladsl.ReplicationSettings

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

object ReplicationInterceptorSpec {
  private val config = ConfigFactory.parseString(s"""
    pekko.actor.provider = cluster
    pekko.cluster.jmx.enabled = off
    pekko.remote.artery.canonical.hostname = "127.0.0.1"
    pekko.remote.artery.canonical.port = 0
    pekko.projection.grpc.producer.query-plugin-id = "test.query"
    test.query.class = "${classOf[SnapshotProducerSpec.LiveOnlyJournalProvider].getName}"
    """)

  trait MyCommand

  private val noProjection: ReplicationProjectionProvider =
    (_, _, _, _) => throw new AssertionError("No other replicas")

  private def eventTimestampRequest(streamId: String): HttpRequest = {
    val message = EventTimestampRequest(streamId, s"$streamId|entity", 1L).toByteArray
    // gRPC framing: not compressed, length of the message, and the message
    val frame = ByteBuffer.allocate(5 + message.length).put(0.toByte).putInt(message.length).put(message).array()
    HttpRequest(
      HttpMethods.POST,
      s"/${EventProducerService.name}/EventTimestamp",
      headers = List(RawHeader("te", "trailers")),
      entity = HttpEntity(ContentType(MediaType.applicationBinary("grpc+proto", MediaType.Compressible)), frame))
  }

  private def grpcStatus(response: HttpResponse): Option[String] = {
    val trailers = response.attribute(AttributeKeys.trailer).toList.flatMap(_.headers)
    (response.headers.map(h => h.lowercaseName -> h.value) ++ trailers).collectFirst {
      case ("grpc-status", status) => status
    }
  }
}

class ReplicationInterceptorSpec
    extends ScalaTestWithActorTestKit(ReplicationInterceptorSpec.config)
    with AnyWordSpecLike
    with LogCapturing {
  import ReplicationInterceptorSpec._

  private val permissionDenied = Some(Status.PERMISSION_DENIED.getCode.value.toString)

  private def denied() = new GrpcServiceException(Status.PERMISSION_DENIED)

  "The service handler of a replicated entity" should {
    "use the interceptor of the settings" in {
      val entityType = "scala-interceptor"
      val streamIds = createTestProbe[String]()
      val settings = ReplicationSettings[MyCommand](
        entityType,
        ReplicaId("local"),
        EventProducerSettings(system),
        Set.empty[Replica],
        1.second,
        1,
        noProjection)
        .withEventProducerInterceptor { (streamId, _) =>
          streamIds.ref ! streamId
          Future.failed(denied())
        }
      val behaviorFactory: ReplicatedBehaviors[MyCommand, String, Unit] => Behavior[MyCommand] =
        _ => Behaviors.empty[MyCommand]
      val replication = Replication.grpcReplication[MyCommand, String, Unit](settings)(behaviorFactory)

      val response = replication.createSingleServiceHandler()(eventTimestampRequest(entityType)).futureValue
      streamIds.expectMessage(entityType)
      grpcStatus(response) shouldBe permissionDenied
    }

    "use the interceptor of the Java settings" in {
      val entityType = "java-interceptor"
      val streamIds = createTestProbe[String]()
      val settings = JReplicationSettings
        .create(
          classOf[MyCommand],
          entityType,
          ReplicaId("local"),
          EventProducerSettings(system),
          Collections.emptySet[JReplica](),
          Duration.ofSeconds(1),
          1,
          (_, _, _, _) => throw new AssertionError("No other replicas"))
        .withEventProducerInterceptor { (streamId, _) =>
          streamIds.ref ! streamId
          CompletableFuture.failedFuture[Done](denied())
        }
      val behaviorFactory: JFunction[JReplicatedBehaviors[MyCommand, String, Unit], Behavior[MyCommand]] =
        _ => Behaviors.empty[MyCommand]
      val replication = JReplication.grpcReplication(settings, behaviorFactory, system)

      val response = replication
        .createSingleServiceHandler()(eventTimestampRequest(entityType))
        .asScala
        .futureValue
        .asInstanceOf[HttpResponse]
      streamIds.expectMessage(entityType)
      grpcStatus(response) shouldBe permissionDenied
    }
  }
}
