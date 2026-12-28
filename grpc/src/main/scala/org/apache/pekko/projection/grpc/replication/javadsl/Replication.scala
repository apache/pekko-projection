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

package org.apache.pekko.projection.grpc.replication.javadsl

import java.util.Collections
import java.util.Optional
import java.util.concurrent.CompletionStage
import java.util.function.Predicate

import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Behavior
import pekko.annotation.ApiMayChange
import pekko.annotation.DoNotInherit
import pekko.cluster.sharding.typed.ReplicatedEntity
import pekko.cluster.sharding.typed.javadsl.Entity
import pekko.cluster.sharding.typed.javadsl.EntityContext
import pekko.cluster.sharding.typed.javadsl.EntityRef
import pekko.cluster.sharding.typed.javadsl.EntityTypeKey
import pekko.grpc.javadsl.ServiceHandler
import pekko.http.javadsl.model.HttpRequest
import pekko.http.javadsl.model.HttpResponse
import pekko.japi.function.{ Function => JFunction }
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.ReplicationId
import pekko.persistence.typed.internal.ReplicationContextImpl
import pekko.persistence.typed.javadsl.ReplicationContext
import pekko.persistence.typed.scaladsl.ReplicatedEventSourcing
import pekko.projection.grpc.consumer.javadsl.EventProducerPushDestination
import pekko.projection.grpc.producer.javadsl.EventProducer
import pekko.projection.grpc.producer.javadsl.EventProducerSource
import pekko.projection.grpc.replication.internal.ReplicationImpl
import pekko.projection.grpc.replication.scaladsl.{ ReplicationSettings => SReplicationSettings }

/**
 * Created using `Replication.grpcReplication`, which starts sharding with the entity and
 * replication stream consumers but not the replication endpoint needed to publish events to other replication places.
 *
 * @tparam Command The type of commands the Replicated Event Sourced Entity accepts
 *
 * Not for user extension
 */
@ApiMayChange
@DoNotInherit
trait Replication[Command] {

  /**
   * If combining multiple entity types replicated, or combining with direct usage of
   * Pekko Projection gRPC you will have to use the EventProducerSource of each of them
   * in a set passed to EventProducer.grpcServiceHandler to create a single gRPC endpoint
   *
   * @since 2.0.0
   */
  def eventProducerSource: EventProducerSource

  /**
   * The push destination that accepts events from edge replicas, defined if edge replication is enabled with
   * `ReplicationSettings.withEdgeReplication`. If combining multiple replicated entity types, or combining with
   * destinations for event producer push, you will have to use the destination of each of them in a set passed to
   * EventProducerPushDestination.grpcServiceHandler to create a single gRPC endpoint.
   *
   * @since 2.0.0
   */
  def eventProducerPushDestination: Optional[EventProducerPushDestination]

  /**
   * If only replicating one Replicated Event Sourced Entity and not using
   * Pekko Projection gRPC this endpoint factory can be used to get a partial function
   * that can be served/bound with a Pekko HTTP/2 server. It includes the service that accepts
   * events from edge replicas, if edge replication is enabled.
   */
  def createSingleServiceHandler(): JFunction[HttpRequest, CompletionStage[HttpResponse]]

  /**
   * Entity type key for looking up the entities
   */
  def entityTypeKey: EntityTypeKey[Command]

  /**
   * Shortcut for creating EntityRefs for the sharded Replicated Event Sourced entities for
   * sending commands.
   */
  def entityRefFactory: java.util.function.Function[String, EntityRef[Command]]
}

@ApiMayChange
object Replication {

  /**
   * Called to bootstrap the entity on each cluster node in each of the replicas.
   *
   * Important: Note that this does not publish the endpoint, additional steps are needed!
   */
  def grpcReplication[Command, Event, State](
      settings: ReplicationSettings[Command],
      replicatedBehaviorFactory: JFunction[? >: ReplicatedBehaviors[Command, Event, State], ? <: Behavior[Command]],
      system: ActorSystem[?]): Replication[Command] = {

    val scalaReplicationSettings = settings.toScala
    val replicatedEntity = createReplicatedEntity(settings, scalaReplicationSettings, replicatedBehaviorFactory)

    val scalaRESOG =
      ReplicationImpl.grpcReplication[Command, Event, State](
        scalaReplicationSettings,
        replicatedEntity)(system)
    val jEventProducerSource = EventProducerSource.fromScala(scalaRESOG.eventProducerSource)
    val jEventProducerPushDestination: Optional[EventProducerPushDestination] =
      scalaRESOG.eventProducerPushDestination.map(EventProducerPushDestination.fromScala).toJava

    new Replication[Command] {
      override def eventProducerSource: EventProducerSource = jEventProducerSource

      override def eventProducerPushDestination: Optional[EventProducerPushDestination] =
        jEventProducerPushDestination

      override def createSingleServiceHandler(): JFunction[HttpRequest, CompletionStage[HttpResponse]] = {
        val handler = EventProducer.grpcServiceHandler(
          system,
          Collections.singleton(jEventProducerSource),
          settings.eventProducerInterceptor)
        if (jEventProducerPushDestination.isPresent)
          // fold in the gRPC service that accepts events pushed from the edge
          ServiceHandler.concatOrNotFound(
            handler,
            EventProducerPushDestination.grpcServiceHandler(jEventProducerPushDestination.get, system))
        else handler
      }

      override def entityTypeKey: EntityTypeKey[Command] =
        scalaRESOG.entityTypeKey.asJava

      override def entityRefFactory: java.util.function.Function[String, EntityRef[Command]] =
        (entityId: String) => scalaRESOG.entityRefFactory.apply(entityId).asJava

      override def toString: String = scalaRESOG.toString
    }
  }

  /**
   * Called to bootstrap the entity on each cluster node in each of the replicas.
   *
   * The producer predicate selects the envelopes included in the live producer stream. It replaces a producer
   * filter that is defined in the `settings`, and is the same as using `settings.withProducerFilter`.
   *
   * Important: Note that this does not publish the endpoint, additional steps are needed!
   */
  def grpcReplication[Command, Event, State](
      settings: ReplicationSettings[Command],
      producerFilter: Predicate[? >: EventEnvelope[Event]],
      replicatedBehaviorFactory: JFunction[? >: ReplicatedBehaviors[Command, Event, State], ? <: Behavior[Command]],
      system: ActorSystem[?]): Replication[Command] =
    grpcReplication[Command, Event, State](
      settings.withProducerFilter[Event](producerFilter),
      replicatedBehaviorFactory,
      system)

  /**
   * Called to bootstrap the entity on each edge node. In edge mode all connections for replication
   * come from the edge node to the cloud. The cloud service needs to be configured for regular gRPC replication
   * with edge replication enabled through `ReplicationSettings.withEdgeReplication(true)`.
   *
   * Each edge replica must use a unique replica id.
   *
   * The cloud replicas do not know about the edge replica ids up front (they should not be in their "other replicas"
   * set).
   *
   * An edge replica can connect to more than one cloud replica for redundancy (but only one is required).
   *
   * @since 2.0.0
   */
  def grpcEdgeReplication[Command, Event, State](
      settings: ReplicationSettings[Command],
      replicatedBehaviorFactory: JFunction[? >: ReplicatedBehaviors[Command, Event, State], ? <: Behavior[Command]],
      system: ActorSystem[?]): EdgeReplication[Command] = {
    val scalaReplicationSettings = settings.toScala
    val replicatedEntity = createReplicatedEntity(settings, scalaReplicationSettings, replicatedBehaviorFactory)

    val scalaEdgeReplication =
      ReplicationImpl.grpcEdgeReplication[Command](scalaReplicationSettings, replicatedEntity)(system)

    new EdgeReplication[Command] {
      override def entityTypeKey: EntityTypeKey[Command] =
        scalaEdgeReplication.entityTypeKey.asJava

      override def entityRefFactory: java.util.function.Function[String, EntityRef[Command]] =
        (entityId: String) => scalaEdgeReplication.entityRefFactory.apply(entityId).asJava

      override def toString: String = scalaEdgeReplication.toString
    }
  }

  private def createReplicatedEntity[Command, Event, State](
      settings: ReplicationSettings[Command],
      scalaReplicationSettings: SReplicationSettings[Command],
      replicatedBehaviorFactory: JFunction[? >: ReplicatedBehaviors[Command, Event, State], ? <: Behavior[Command]])
      : ReplicatedEntity[Command] =
    ReplicatedEntity[Command](
      settings.selfReplicaId,
      settings.configureEntity
        .apply(
          Entity.of(
            settings.entityTypeKey,
            { (entityContext: EntityContext[Command]) =>
              val replicationId =
                ReplicationId(entityContext.getEntityTypeKey.name, entityContext.getEntityId, settings.selfReplicaId)
              val replicatedBehaviors: ReplicatedBehaviors[Command, Event, State] = factory =>
                ReplicatedEventSourcing.externalReplication(
                  replicationId,
                  scalaReplicationSettings.otherReplicas.map(_.replicaId) + settings.selfReplicaId)(
                  replicationContext =>
                    factory
                      .apply(replicationContext.asInstanceOf[ReplicationContext])
                      .createEventSourcedBehavior()
                      // MEH
                      .withReplication(replicationContext.asInstanceOf[ReplicationContextImpl]))
              val behavior: Behavior[Command] = replicatedBehaviorFactory.apply(replicatedBehaviors)
              behavior
            }))
        .toScala)

}

/**
 * Created using `Replication.grpcEdgeReplication`, which starts sharding with the entity, the replication stream
 * consumers and the producers that push the events of the edge replica.
 *
 * Not for user extension
 *
 * @since 2.0.0
 */
@ApiMayChange
@DoNotInherit
trait EdgeReplication[Command] {

  /**
   * Entity type key for looking up the entities
   */
  def entityTypeKey: EntityTypeKey[Command]

  /**
   * Shortcut for creating EntityRefs for the sharded Replicated Event Sourced entities for
   * sending commands.
   */
  def entityRefFactory: java.util.function.Function[String, EntityRef[Command]]
}
