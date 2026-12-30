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

import java.time.Duration
import java.util.Collections
import java.util.Optional
import java.util.function.Predicate
import java.util.{ List => JList }
import java.util.{ Set => JSet }

import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._
import scala.jdk.OptionConverters._

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.annotation.DoNotInherit
import pekko.annotation.InternalApi
import pekko.cluster.sharding.typed.ShardingEnvelope
import pekko.cluster.sharding.typed.javadsl.Entity
import pekko.cluster.sharding.typed.javadsl.EntityTypeKey
import pekko.grpc.GrpcClientSettings
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.ReplicaId
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.internal.TopicFilter
import pekko.projection.grpc.producer.EventProducerSettings
import pekko.projection.grpc.producer.javadsl.EventProducerInterceptor
import pekko.projection.grpc.producer.javadsl.EventProducerInterceptorAdapter
import pekko.projection.grpc.replication.internal.ReplicaImpl
import pekko.projection.grpc.replication.internal.ReplicationProjectionProviderAdapter
import pekko.projection.grpc.replication.scaladsl.{ ReplicationSettings => SReplicationSettings }

import com.typesafe.config.Config

object ReplicationSettings {

  /**
   * Settings for replicating an entity over gRPC
   *
   * Note: The replica ids and the entity type name is used as id in offset tracking, changing those will replay
   * events from the start.
   *
   * @param entityTypeName                A name for the type of replicated entity
   * @param selfReplicaId                 The replica id of this node, must not be present among 'otherReplicas'
   * @param eventProducerSettings         Event producer settings for the event stream published by this replica
   * @param replicas                      One entry for each replica to replicate into this replica (if it contains self replica id that is filtered out)
   *                                      to create the `otherReplicas` set.
   * @param entityEventReplicationTimeout A timeout for the replication event, needs to be large enough for the time
   *                                      of sending a message across sharding and persisting it in the local replica
   *                                      of an entity. Hitting this timeout means the entire replication stream will
   *                                      back off and restart.
   * @param replicationProjectionProvider Factory for the projection to use on the consuming side
   * @param parallelUpdates               Maximum number of parallel updates sent over sharding to the destination entities
   */
  def create[Command](
      commandClass: Class[Command],
      entityTypeName: String,
      selfReplicaId: ReplicaId,
      eventProducerSettings: EventProducerSettings,
      replicas: JSet[? <: Replica],
      entityEventReplicationTimeout: Duration,
      parallelUpdates: Int,
      replicationProjectionProvider: ReplicationProjectionProvider): ReplicationSettings[Command] = {
    val entityTypeKey = EntityTypeKey.create(commandClass, entityTypeName)
    val otherReplicas = replicas.asScala.toSet[Replica].filter(_.replicaId != selfReplicaId).asJava
    new ReplicationSettings[Command](
      selfReplicaId,
      entityTypeKey,
      eventProducerSettings,
      entityTypeName,
      otherReplicas,
      entityEventReplicationTimeout,
      parallelUpdates,
      replicationProjectionProvider,
      Optional.empty(),
      identity,
      producerFilter = _ => true,
      initialConsumerFilter = Collections.emptyList(),
      acceptEdgeReplication = false,
      // no system config to get defaults from, repeating config file defaults
      edgeReplicationDeliveryRetries = 3,
      edgeReplicationDeliveryMinBackoff = Duration.ofMillis(250),
      edgeReplicationDeliveryMaxBackoff = Duration.ofSeconds(5))
  }

  /**
   * Create settings from config, the system config is expected to contain a block with the entity type key name.
   * Each replica is further expected to have a top level config entry 'pekko.grpc.client.[replica-id]' with Pekko gRPC
   * client config for reaching the replica from the other replicas.
   */
  def create[Command](
      commandClass: Class[Command],
      entityTypeName: String,
      replicationProjectionProvider: ReplicationProjectionProvider,
      system: ActorSystem[?]): ReplicationSettings[Command] = {
    val config = system.settings.config.getConfig(entityTypeName)
    val replicationConfig = system.settings.config.getConfig("pekko.projection.grpc.replication")
    val selfReplicaId = ReplicaId(config.getString("self-replica-id"))
    val grpcClientFallBack = system.settings.config.getConfig("""pekko.grpc.client."*"""")
    val allReplicas: Set[Replica] = config
      .getConfigList("replicas")
      .asScala
      .toSet
      .map { (config: Config) =>
        val replicaId = config.getString("replica-id")
        val clientConfig =
          config.getConfig("grpc.client").withFallback(grpcClientFallBack)

        val consumersOnRole =
          if (config.hasPath("consumers-on-cluster-role")) Some(config.getString("consumers-on-cluster-role"))
          else None
        new ReplicaImpl(
          ReplicaId(replicaId),
          numberOfConsumers = config.getInt("number-of-consumers"),
          // so org.apache.pekko.grpc.client.[replica-id]
          grpcClientSettings = GrpcClientSettings.fromConfig(clientConfig)(system),
          None,
          consumersOnRole): Replica
      }
    val otherReplicas = allReplicas.filter(_.replicaId != selfReplicaId).asJava
    val entityTypeKey = EntityTypeKey.create(commandClass, entityTypeName)

    new ReplicationSettings[Command](
      selfReplicaId = selfReplicaId,
      entityTypeKey = entityTypeKey,
      eventProducerSettings = EventProducerSettings(system),
      streamId = entityTypeName,
      otherReplicas = otherReplicas,
      entityEventReplicationTimeout = config
        .getDuration("entity-event-replication-timeout"),
      parallelUpdates = config.getInt("parallel-updates"),
      replicationProjectionProvider = replicationProjectionProvider,
      Optional.empty(),
      identity,
      producerFilter = _ => true,
      initialConsumerFilter = Collections.emptyList(),
      acceptEdgeReplication = replicationConfig.getBoolean("accept-edge-replication"),
      edgeReplicationDeliveryRetries = replicationConfig.getInt("edge-replication-delivery-retries"),
      edgeReplicationDeliveryMinBackoff = replicationConfig.getDuration("edge-replication-delivery-min-backoff"),
      edgeReplicationDeliveryMaxBackoff = replicationConfig.getDuration("edge-replication-delivery-max-backoff"))
  }
}

/**
 * Not for user extension, construct using ReplicationSettings#create
 */
@ApiMayChange
@DoNotInherit
final class ReplicationSettings[Command] private (
    val selfReplicaId: ReplicaId,
    val entityTypeKey: EntityTypeKey[Command],
    val eventProducerSettings: EventProducerSettings,
    val streamId: String,
    val otherReplicas: JSet[Replica],
    val entityEventReplicationTimeout: Duration,
    val parallelUpdates: Int,
    val replicationProjectionProvider: ReplicationProjectionProvider,
    val eventProducerInterceptor: Optional[EventProducerInterceptor],
    val configureEntity: java.util.function.Function[
      Entity[Command, ShardingEnvelope[Command]],
      Entity[Command, ShardingEnvelope[Command]]],
    val producerFilter: Predicate[EventEnvelope[Any]],
    val initialConsumerFilter: JList[ConsumerFilter.FilterCriteria],
    val acceptEdgeReplication: Boolean,
    val edgeReplicationDeliveryRetries: Int,
    val edgeReplicationDeliveryMinBackoff: Duration,
    val edgeReplicationDeliveryMaxBackoff: Duration) {

  def withSelfReplicaId(selfReplicaId: ReplicaId): ReplicationSettings[Command] =
    copy(selfReplicaId = selfReplicaId)

  def withEventProducerSettings(eventProducerSettings: EventProducerSettings): ReplicationSettings[Command] =
    copy(eventProducerSettings = eventProducerSettings)

  def withStreamId(streamId: String): ReplicationSettings[Command] =
    copy(streamId = streamId)

  def withOtherReplicas(otherReplicas: JSet[? <: Replica]): ReplicationSettings[Command] =
    copy(otherReplicas = java.util.Collections.unmodifiableSet[Replica](otherReplicas))

  /**
   * Set the timeout for events being completely processed after arriving to a node in the replication stream
   */
  def withEntityEventReplicationTimeout(duration: Duration): ReplicationSettings[Command] =
    copy(entityEventReplicationTimeout = duration)

  /**
   * Run up to this many parallel updates over sharding. Note however that updates for the same persistence id
   * is always sequential.
   */
  def withParallelUpdates(parallelUpdates: Int): ReplicationSettings[Command] =
    copy(parallelUpdates = parallelUpdates)

  /**
   * Change projection provider
   */
  def withProjectionProvider(projectionProvider: ReplicationProjectionProvider): ReplicationSettings[Command] =
    copy(projectionProvider = projectionProvider)

  /**
   * Add an interceptor to the gRPC event producer for example for authentication of incoming requests.
   *
   * When edge replication is accepted, with `withEdgeReplication`, the interceptor is also invoked for the
   * incoming connections of the edge replicas that push events.
   */
  def withEventProducerInterceptor(interceptor: EventProducerInterceptor): ReplicationSettings[Command] =
    copy(eventProducerInterceptor = Optional.of(interceptor))

  /**
   * Allows for changing the settings of the replicated entity, such as stop message, passivation strategy etc.
   */
  def configureEntity(
      configure: java.util.function.Function[
        Entity[Command, ShardingEnvelope[Command]],
        Entity[Command, ShardingEnvelope[Command]]]): ReplicationSettings[Command] =
    copy(configureEntity = configure)

  /**
   * Only emit the events that match the `producerFilter` predicate to the other replicas, for example based on tags.
   * This replaces any previous producer filter.
   *
   * @since 2.0.0
   */
  def withProducerFilter[Event](producerFilter: Predicate[? >: EventEnvelope[Event]]): ReplicationSettings[Command] =
    copy(producerFilter = producerFilter.asInstanceOf[Predicate[EventEnvelope[Any]]])

  /**
   * Only emit the events that match the topic expression to the other replicas. The topic of an event is defined
   * by a tag with the `topic-tag-prefix` of the `eventProducerSettings`. Set those settings before calling this
   * method, because the prefix is read when the filter is created. This replaces any previous producer filter.
   *
   * @since 2.0.0
   */
  def withProducerFilterTopicExpression(topicExpression: String): ReplicationSettings[Command] = {
    val topicFilter = TopicFilter(topicExpression, eventProducerSettings.topicTagPrefix)
    withProducerFilter[Any](env => topicFilter(env))
  }

  /**
   * Set the initial consumer filter to use for events from the other replicas. Only use this for static, up front
   * consumer filters. If the consumer filter is also updated dynamically, criteria of this initial filter that
   * have been removed are added again when the replication is started.
   *
   * @since 2.0.0
   */
  def withInitialConsumerFilter(
      initialConsumerFilter: JList[? <: ConsumerFilter.FilterCriteria]): ReplicationSettings[Command] =
    copy(initialConsumerFilter = JList.copyOf[ConsumerFilter.FilterCriteria](initialConsumerFilter))

  /**
   * Allow edge replicas to connect and replicate updates, default is to not allow.
   *
   * The interceptor of `withEventProducerInterceptor` is also invoked for the incoming connections of the edge
   * replicas that push events, with the same stream id and the request metadata of the connection.
   *
   * @since 2.0.0
   */
  def withEdgeReplication(edgeReplicationAllowed: Boolean): ReplicationSettings[Command] =
    copy(acceptEdgeReplication = edgeReplicationAllowed)

  /**
   * Replicated Event Sourcing from the edge sends each event over sharding. If that delivery fails or times out,
   * it is retried this number of times.
   *
   * @since 2.0.0
   */
  def withEdgeReplicationDeliveryRetries(retries: Int): ReplicationSettings[Command] =
    copy(edgeReplicationDeliveryRetries = retries)

  /**
   * @since 2.0.0
   */
  def withEdgeReplicationDeliveryMinBackoff(minBackoff: Duration): ReplicationSettings[Command] =
    copy(edgeReplicationDeliveryMinBackoff = minBackoff)

  /**
   * @since 2.0.0
   */
  def withEdgeReplicationDeliveryMaxBackoff(maxBackoff: Duration): ReplicationSettings[Command] =
    copy(edgeReplicationDeliveryMaxBackoff = maxBackoff)

  private def copy(
      selfReplicaId: ReplicaId = selfReplicaId,
      entityTypeKey: EntityTypeKey[Command] = entityTypeKey,
      eventProducerSettings: EventProducerSettings = eventProducerSettings,
      streamId: String = streamId,
      otherReplicas: JSet[Replica] = otherReplicas,
      entityEventReplicationTimeout: Duration = entityEventReplicationTimeout,
      parallelUpdates: Int = parallelUpdates,
      projectionProvider: ReplicationProjectionProvider = replicationProjectionProvider,
      eventProducerInterceptor: Optional[EventProducerInterceptor] = eventProducerInterceptor,
      configureEntity: java.util.function.Function[
        Entity[Command, ShardingEnvelope[Command]],
        Entity[Command, ShardingEnvelope[Command]]] = configureEntity,
      producerFilter: Predicate[EventEnvelope[Any]] = producerFilter,
      initialConsumerFilter: JList[ConsumerFilter.FilterCriteria] = initialConsumerFilter,
      acceptEdgeReplication: Boolean = acceptEdgeReplication,
      edgeReplicationDeliveryRetries: Int = edgeReplicationDeliveryRetries,
      edgeReplicationDeliveryMinBackoff: Duration = edgeReplicationDeliveryMinBackoff,
      edgeReplicationDeliveryMaxBackoff: Duration = edgeReplicationDeliveryMaxBackoff)
      : ReplicationSettings[Command] =
    new ReplicationSettings[Command](
      selfReplicaId,
      entityTypeKey,
      eventProducerSettings,
      streamId,
      otherReplicas,
      entityEventReplicationTimeout,
      parallelUpdates,
      projectionProvider,
      eventProducerInterceptor,
      configureEntity,
      producerFilter,
      initialConsumerFilter,
      acceptEdgeReplication,
      edgeReplicationDeliveryRetries,
      edgeReplicationDeliveryMinBackoff,
      edgeReplicationDeliveryMaxBackoff)

  override def toString =
    s"ReplicationSettings($selfReplicaId, $entityTypeKey, $streamId, ${otherReplicas.asScala.mkString(", ")})"

  /**
   * INTERNAL API
   */
  @InternalApi
  private[pekko] def toScala: SReplicationSettings[Command] = {
    val scalaSettings = SReplicationSettings[Command](
      entityTypeKey = entityTypeKey.asScala,
      selfReplicaId = selfReplicaId,
      eventProducerSettings = eventProducerSettings,
      otherReplicas = otherReplicas.asScala.map(_.toScala).toSet,
      entityEventReplicationTimeout = entityEventReplicationTimeout.toScala,
      parallelUpdates = parallelUpdates,
      replicationProjectionProvider = ReplicationProjectionProviderAdapter.toScala(replicationProjectionProvider))
      .withProducerFilter[Any](producerFilter.test)
      .withInitialConsumerFilter(initialConsumerFilter.asScala.toVector)
      .withEdgeReplication(acceptEdgeReplication)
      .withEdgeReplicationDeliveryRetries(edgeReplicationDeliveryRetries)
      .withEdgeReplicationDeliveryMinBackoff(edgeReplicationDeliveryMinBackoff.toScala)
      .withEdgeReplicationDeliveryMaxBackoff(edgeReplicationDeliveryMaxBackoff.toScala)
    // the interceptor also guards the push destination of edge replication, which is created from the Scala settings
    eventProducerInterceptor.toScala.fold(scalaSettings) { interceptor =>
      scalaSettings.withEventProducerInterceptor(new EventProducerInterceptorAdapter(interceptor))
    }
  }

}
