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

package org.apache.pekko.projection.grpc.replication.scaladsl

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Behavior
import pekko.grpc.scaladsl.ServiceHandler
import pekko.http.scaladsl.Http
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination
import pekko.projection.grpc.producer.scaladsl.EventProducer
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource

object ProducerApiSample {

  trait MyCommand
  object MyReplicatedBehavior {
    def apply(r: ReplicatedBehaviors[MyCommand, String, String]): Behavior[MyCommand] = ???
  }

  def otherReplication: Replication[Unit] = ???
  def multiEventProducers(settings: ReplicationSettings[MyCommand], host: String, port: Int)(
      implicit system: ActorSystem[?]): Unit = {
    // #multi-service
    val replication: Replication[MyCommand] =
      Replication.grpcReplication(settings)(MyReplicatedBehavior.apply)

    val allSources: Set[EventProducerSource] = {
      Set(
        replication.eventProducerSource,
        // producers from other replicated entities or gRPC projections
        otherReplication.eventProducerSource)
    }
    val route = EventProducer.grpcServiceHandler(allSources)

    val handler = ServiceHandler.concatOrNotFound(route)
    // #multi-service

    val _ = Http().newServerAt(host, port).bind(handler)
  }

  def edgeReplication(settings: ReplicationSettings[MyCommand])(implicit system: ActorSystem[?]): Unit = {
    // #init-edge
    // on the edge: `settings` has the cloud replicas to connect to as other replicas, no endpoint is bound
    val edgeReplication: Replication.EdgeReplication[MyCommand] =
      Replication.grpcEdgeReplication(settings)(MyReplicatedBehavior.apply)
    // #init-edge
    val _ = edgeReplication.entityRefFactory("entity-1")
  }

  def acceptEdgeReplication(settings: ReplicationSettings[MyCommand], host: String, port: Int)(
      implicit system: ActorSystem[?]): Unit = {
    // #init-allow-edge
    // in the cloud: the endpoint also accepts the events that are pushed from the edge
    val replication: Replication[MyCommand] =
      Replication.grpcReplication(settings.withEdgeReplication(true))(MyReplicatedBehavior.apply)

    val handler = ServiceHandler.concatOrNotFound(replication.createSingleServiceHandler())
    // #init-allow-edge

    val _ = Http().newServerAt(host, port).bind(handler)
  }

  def multiEdgeReplication(settings: ReplicationSettings[MyCommand], host: String, port: Int)(
      implicit system: ActorSystem[?]): Unit = {
    // #multi-service-edge
    val replication: Replication[MyCommand] =
      Replication.grpcReplication(settings.withEdgeReplication(true))(MyReplicatedBehavior.apply)

    val allSources: Set[EventProducerSource] =
      Set(replication.eventProducerSource, otherReplication.eventProducerSource)
    // the destinations of the replicated entities that accept edge replication,
    // and possibly destinations for event producer push
    val allDestinations: Set[EventProducerPushDestination] =
      Set(replication.eventProducerPushDestination, otherReplication.eventProducerPushDestination).flatten

    val handler = ServiceHandler.concatOrNotFound(
      EventProducer.grpcServiceHandler(allSources),
      EventProducerPushDestination.grpcServiceHandler(allDestinations))
    // #multi-service-edge

    val _ = Http().newServerAt(host, port).bind(handler)
  }

}
