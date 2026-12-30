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

import scala.concurrent.Future

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Behavior
import pekko.annotation.ApiMayChange
import pekko.annotation.DoNotInherit
import pekko.cluster.sharding.typed.ReplicatedEntity
import pekko.cluster.sharding.typed.scaladsl.Entity
import pekko.cluster.sharding.typed.scaladsl.EntityRef
import pekko.cluster.sharding.typed.scaladsl.EntityTypeKey
import pekko.http.scaladsl.model.HttpRequest
import pekko.http.scaladsl.model.HttpResponse
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.ReplicationId
import pekko.persistence.typed.scaladsl.ReplicatedEventSourcing
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource
import pekko.projection.grpc.replication.internal.ReplicationImpl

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
   * If combining multiple replicated entity types, or combining with direct usage of
   * Pekko Projection gRPC, you will have to use the EventProducerSource of each of them
   * in a set passed to EventProducer.grpcServiceHandler to create a single gRPC endpoint.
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
  def eventProducerPushDestination: Option[EventProducerPushDestination]

  /**
   * If only replicating one Replicated Event Sourced Entity and not using
   * Pekko Projection gRPC this endpoint factory can be used to get a partial function
   * that can be served/bound with a Pekko HTTP/2 server. It includes the service that accepts
   * events from edge replicas, if edge replication is enabled.
   */
  def createSingleServiceHandler: () => PartialFunction[HttpRequest, Future[HttpResponse]]

  /**
   * Entity type key for looking up the entities
   */
  def entityTypeKey: EntityTypeKey[Command]

  /**
   * Shortcut for creating EntityRefs for the sharded Replicated Event Sourced entities for
   * sending commands.
   */
  def entityRefFactory: String => EntityRef[Command]
}

@ApiMayChange
object Replication {

  /**
   * Called to bootstrap the entity on each cluster node in each of the replicas.
   *
   * Important: Note that this does not publish the endpoint, additional steps are needed!
   */
  def grpcReplication[Command, Event, State](settings: ReplicationSettings[Command])(
      replicatedBehaviorFactory: ReplicatedBehaviors[Command, Event, State] => Behavior[Command])(
      implicit system: ActorSystem[?]): Replication[Command] =
    ReplicationImpl.grpcReplication[Command, Event, State](
      settings,
      replicatedEntity(settings, replicatedBehaviorFactory))

  /**
   * Called to bootstrap the entity on each cluster node in each of the replicas.
   *
   * Only the events that match the `producerFilter` predicate are emitted to the other replicas. It replaces
   * a producer filter that is defined in the `settings`, and is the same as using `settings.withProducerFilter`.
   *
   * Important: Note that this does not publish the endpoint, additional steps are needed!
   */
  def grpcReplication[Command, Event, State](
      settings: ReplicationSettings[Command],
      producerFilter: EventEnvelope[Event] => Boolean)(
      replicatedBehaviorFactory: ReplicatedBehaviors[Command, Event, State] => Behavior[Command])(
      implicit system: ActorSystem[?]): Replication[Command] =
    grpcReplication[Command, Event, State](settings.withProducerFilter(producerFilter))(replicatedBehaviorFactory)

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
  def grpcEdgeReplication[Command, Event, State](settings: ReplicationSettings[Command])(
      replicatedBehaviorFactory: ReplicatedBehaviors[Command, Event, State] => Behavior[Command])(
      implicit system: ActorSystem[?]): EdgeReplication[Command] =
    ReplicationImpl.grpcEdgeReplication[Command](settings, replicatedEntity(settings, replicatedBehaviorFactory))

  private def replicatedEntity[Command, Event, State](
      settings: ReplicationSettings[Command],
      replicatedBehaviorFactory: ReplicatedBehaviors[Command, Event, State] => Behavior[Command])
      : ReplicatedEntity[Command] =
    ReplicatedEntity(
      settings.selfReplicaId,
      settings.configureEntity.apply(Entity(settings.entityTypeKey) { entityContext =>
        val replicationId =
          ReplicationId(entityContext.entityTypeKey.name, entityContext.entityId, settings.selfReplicaId)
        replicatedBehaviorFactory { factory =>
          ReplicatedEventSourcing.externalReplication(
            replicationId,
            settings.otherReplicas.map(_.replicaId) + settings.selfReplicaId)(factory)
        }
      }))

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
    def entityRefFactory: String => EntityRef[Command]
  }
}
