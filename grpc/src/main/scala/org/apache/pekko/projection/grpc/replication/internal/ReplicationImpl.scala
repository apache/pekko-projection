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

package org.apache.pekko.projection.grpc.replication.internal

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.ExtendedActorSystem
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.annotation.InternalApi
import pekko.cluster.ClusterActorRefProvider
import pekko.cluster.sharding.typed.ClusterShardingSettings
import pekko.cluster.sharding.typed.ReplicatedEntity
import pekko.cluster.sharding.typed.ShardedDaemonProcessSettings
import pekko.cluster.sharding.typed.scaladsl.ClusterSharding
import pekko.cluster.sharding.typed.scaladsl.EntityRef
import pekko.cluster.sharding.typed.scaladsl.EntityTypeKey
import pekko.cluster.sharding.typed.scaladsl.ShardedDaemonProcess
import pekko.http.scaladsl.model.HttpRequest
import pekko.http.scaladsl.model.HttpResponse
import pekko.persistence.Persistence
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.PublishedEvent
import pekko.persistence.typed.ReplicationId
import pekko.persistence.typed.internal.PublishedEventImpl
import pekko.persistence.typed.internal.ReplicatedEventMetadata
import pekko.persistence.typed.internal.ReplicatedPublishedEventMetaData
import pekko.projection.ProjectionBehavior
import pekko.projection.ProjectionContext
import pekko.projection.ProjectionId
import pekko.projection.eventsourced.scaladsl.EventSourcedProvider
import pekko.projection.grpc.consumer.GrpcQuerySettings
import pekko.projection.grpc.consumer.scaladsl.EventProducerPushDestination
import pekko.projection.grpc.consumer.scaladsl.GrpcReadJournal
import pekko.projection.grpc.internal.ProtoAnySerialization
import pekko.projection.grpc.internal.proto.ReplicaInfo
import pekko.projection.grpc.producer.scaladsl.EventProducer
import pekko.projection.grpc.producer.scaladsl.EventProducer.EventProducerSource
import pekko.projection.grpc.producer.scaladsl.EventProducer.Transformation
import pekko.projection.grpc.producer.scaladsl.EventProducerPush
import pekko.projection.grpc.replication.scaladsl.Replica
import pekko.projection.grpc.replication.scaladsl.Replication
import pekko.projection.grpc.replication.scaladsl.Replication.EdgeReplication
import pekko.projection.grpc.replication.scaladsl.ReplicationSettings
import pekko.stream.scaladsl.FlowWithContext
import pekko.util.Timeout

import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] final class ReplicationImpl[Command] private (
    val eventProducerSource: EventProducerSource,
    val createSingleServiceHandler: () => PartialFunction[HttpRequest, Future[HttpResponse]],
    val entityTypeKey: EntityTypeKey[Command],
    val entityRefFactory: String => EntityRef[Command],
    val eventProducerPushDestination: Option[EventProducerPushDestination])
    extends Replication[Command] {
  override def toString: String = s"Replication(${eventProducerSource.entityType}, ${eventProducerSource.streamId})"
}

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object ReplicationImpl {

  private val log = LoggerFactory.getLogger(classOf[ReplicationImpl[?]])

  /**
   * Called to bootstrap the entity on each cluster node in each of the replicas.
   *
   * Important: Note that this does not publish the endpoint, additional steps are needed!
   */
  def grpcReplication[Command, Event, State](
      settings: ReplicationSettings[Command],
      replicatedEntity: ReplicatedEntity[Command])(implicit system: ActorSystem[?]): ReplicationImpl[Command] = {
    require(
      system.classicSystem.asInstanceOf[ExtendedActorSystem].provider.isInstanceOf[ClusterActorRefProvider],
      "Replicated Event Sourcing over gRPC only possible together with Pekko cluster (pekko.actor.provider = cluster)")

    // set up a publisher
    val eps = EventProducerSource(
      settings.entityTypeKey.name,
      settings.streamId,
      Transformation.identity,
      settings.eventProducerSettings,
      settings.producerFilter)
      .withReplicatedEventOriginFilter(new EventOriginFilter(settings.selfReplicaId))

    val sharding = ClusterSharding(system)
    sharding.init(replicatedEntity.entity)

    // sharded daemon process for consuming event stream from the other dc:s
    val entityRefFactory: String => EntityRef[Command] = sharding.entityRefFor(replicatedEntity.entity.typeKey, _)
    settings.otherReplicas.foreach(startConsumer(_, settings, entityRefFactory))

    // Note: the Java Replication creates its own handler from the same parts
    val pushDestination =
      if (settings.acceptEdgeReplication) {
        log.info("Edge replication enabled for Replicated Entity [{}]", settings.entityTypeKey.name)
        val destination =
          EventProducerPushDestination(settings.streamId, protobufDescriptors = Nil).withEdgeReplication(settings)
        // the interceptor that guards the requests to consume events must also guard the pushed events, otherwise
        // an unauthenticated client could still push events
        Some(settings.eventProducerInterceptor.fold(destination) { interceptor =>
          destination.withInterceptor((streamId, metadata) => interceptor.intercept(streamId, metadata))
        })
      } else None

    new ReplicationImpl[Command](
      eventProducerSource = eps,
      createSingleServiceHandler = () => {
        val handler = EventProducer.grpcServiceHandler(Set(eps), settings.eventProducerInterceptor)
        pushDestination match {
          // fold in the gRPC service that accepts events pushed from the edge
          case Some(destination) => handler.orElse(EventProducerPushDestination.grpcServiceHandler(destination))
          case None              => handler
        }
      },
      entityTypeKey = replicatedEntity.entity.typeKey,
      entityRefFactory = entityRefFactory,
      eventProducerPushDestination = pushDestination)
  }

  /**
   * Called to bootstrap the entity on each edge node. Does not need to publish any endpoint, both consuming and
   * producing events are active connections from the edge.
   */
  def grpcEdgeReplication[Command](
      settings: ReplicationSettings[Command],
      replicatedEntity: ReplicatedEntity[Command])(implicit system: ActorSystem[?]): EdgeReplication[Command] = {
    require(
      system.classicSystem.asInstanceOf[ExtendedActorSystem].provider.isInstanceOf[ClusterActorRefProvider],
      "Replicated Event Sourcing over gRPC only possible together with Pekko cluster (pekko.actor.provider = cluster)")

    val sharding = ClusterSharding(system)
    sharding.init(replicatedEntity.entity)

    val shardingEntityRefFactory: String => EntityRef[Command] =
      sharding.entityRefFor(replicatedEntity.entity.typeKey, _)

    settings.otherReplicas.foreach { remoteReplica =>
      log.infoN(
        "Starting edge replication for [{}] between replica [{}] and [{}] at [{}:{}]",
        settings.entityTypeKey.name,
        settings.selfReplicaId.id,
        remoteReplica.replicaId.id,
        remoteReplica.grpcClientSettings.serviceName,
        remoteReplica.grpcClientSettings.defaultPort)
      startConsumer(remoteReplica, settings, shardingEntityRefFactory)
      startProducer(remoteReplica, settings)
    }

    new EdgeReplication[Command] {
      override def entityTypeKey: EntityTypeKey[Command] = replicatedEntity.entity.typeKey
      override def entityRefFactory: String => EntityRef[Command] = shardingEntityRefFactory
      override def toString: String = s"EdgeReplication(${settings.entityTypeKey.name}, ${settings.streamId})"
    }
  }

  /**
   * The edge replica pushes its events to the remote replica, because the remote replica can't connect to the edge.
   */
  private def startProducer[Command](remoteReplica: Replica, settings: ReplicationSettings[Command])(
      implicit system: ActorSystem[?]): Unit = {
    // two underscores, to not collide with the projection that consumes from the same replica
    val projectionName =
      s"RES_${settings.entityTypeKey.name}_${settings.selfReplicaId.id}__${remoteReplica.replicaId.id}"
    require(
      projectionName.size < 255,
      s"The generated projection name for pushing to replica [${remoteReplica.replicaId.id}]: '$projectionName' is " +
      "too long to fit in the database column, must be at most 255 characters. See if you can shorten replica or " +
      "entity type names.")
    val sliceRanges = Persistence(system).sliceRanges(remoteReplica.numberOfConsumers)

    val eps = EventProducerSource(
      settings.entityTypeKey.name,
      settings.streamId,
      Transformation.identity,
      settings.eventProducerSettings,
      settings.producerFilter)
      .withReplicatedEventOriginFilter(new EventOriginFilter(settings.selfReplicaId))

    val push = remoteReplica.additionalQueryRequestMetadata match {
      case None =>
        EventProducerPush[AnyRef](settings.selfReplicaId.id, eps, remoteReplica.grpcClientSettings)
      case Some(metadata) =>
        EventProducerPush[AnyRef](settings.selfReplicaId.id, eps, metadata, remoteReplica.grpcClientSettings)
    }

    // The name includes the entity type and the remote replica, one sharded daemon process for each of them.
    ShardedDaemonProcess(system).init[ProjectionBehavior.Command](
      sanitizeActorName(projectionName),
      remoteReplica.numberOfConsumers,
      { idx =>
        val sliceRange = sliceRanges(idx)
        val projectionKey = s"${sliceRange.min}-${sliceRange.max}"
        val projectionId = ProjectionId(projectionName, projectionKey)

        val sourceProvider = EventSourcedProvider
          .eventsBySlices[AnyRef](system, eps.settings.queryPluginId, eps.entityType, sliceRange.min, sliceRange.max)
        ProjectionBehavior(settings.projectionProvider(projectionId, sourceProvider, push.handler(), system))
      },
      replicationDaemonProcessSettings(remoteReplica),
      Some(ProjectionBehavior.Stop))
  }

  private def replicationDaemonProcessSettings(remoteReplica: Replica)(
      implicit system: ActorSystem[?]): ShardedDaemonProcessSettings = {
    import scala.concurrent.duration._
    val default = ShardedDaemonProcessSettings(system)
    val shardingSettings = default.shardingSettings.getOrElse(ClusterShardingSettings(system))
    // shorter handoff timeout because in some restart backoff it may take a while for the projections to
    // terminate and we don't want to delay sharding rebalance for too long. 10 seconds actually
    // means that it will wait 5 seconds before stopping them hard (5 seconds is reduced in sharding).
    val handOffTimeout = shardingSettings.tuningParameters.handOffTimeout.min(10.seconds)
    val defaultWithShardingSettings = default.withShardingSettings(
      shardingSettings.withTuningParameters(shardingSettings.tuningParameters.withHandOffTimeout(handOffTimeout)))
    remoteReplica.consumersOnClusterRole match {
      case None       => defaultWithShardingSettings
      case Some(role) => defaultWithShardingSettings.withRole(role)
    }
  }

  /**
   * Replica ids and entity type names are used in the names of the sharded daemon processes, and may contain
   * characters that are not allowed in actor names.
   */
  private def sanitizeActorName(text: String): String =
    URLEncoder.encode(text, StandardCharsets.UTF_8)

  private def startConsumer[C](
      remoteReplica: Replica,
      settings: ReplicationSettings[C],
      entityRefFactory: String => EntityRef[C])(implicit system: ActorSystem[?]): Unit = {
    implicit val timeout: Timeout = settings.entityEventReplicationTimeout
    implicit val ec: ExecutionContext = system.executionContext

    val projectionName =
      s"RES_${settings.entityTypeKey.name}_${settings.selfReplicaId.id}_${remoteReplica.replicaId.id}"
    require(
      projectionName.size < 255,
      s"The generated projection name for replica [${remoteReplica.replicaId.id}]: '$projectionName' is too long to fit " +
      "in the database column, must be at most 255 characters. See if you can shorten replica or entity type names.")
    val sliceRanges = Persistence(system).sliceRanges(remoteReplica.numberOfConsumers)

    val grpcQuerySettings = {
      // the read journal adds the initial filter to the consumer filter of the stream when it is created below
      val s = GrpcQuerySettings(settings.streamId).withInitialConsumerFilter(settings.initialConsumerFilter)
      remoteReplica.additionalQueryRequestMetadata.fold(s)(s.withAdditionalRequestMetadata)
    }
    val replicaInfo = ReplicaInfo(settings.selfReplicaId.id, settings.otherReplicas.toSeq.map(_.replicaId.id))
    val eventsBySlicesQuery = GrpcReadJournal(
      grpcQuerySettings,
      remoteReplica.grpcClientSettings,
      Nil,
      ProtoAnySerialization.Prefer.Scala,
      Some(replicaInfo))
    log.infoN(
      "Starting {} projection streams{} consuming events for Replicated Entity [{}] from [{}] (at {}:{})",
      remoteReplica.numberOfConsumers,
      remoteReplica.consumersOnClusterRole.fold("")(role => s" on nodes with cluster role $role"),
      settings.entityTypeKey.name,
      remoteReplica.replicaId.id,
      remoteReplica.grpcClientSettings.serviceName,
      remoteReplica.grpcClientSettings.defaultPort)

    ShardedDaemonProcess(system).init(sanitizeActorName(projectionName), remoteReplica.numberOfConsumers,
      { idx =>
        val sliceRange = sliceRanges(idx)
        val projectionKey = s"${sliceRange.min}-${sliceRange.max}"
        val projectionId = ProjectionId(projectionName, projectionKey)

        val replicationFlow
            : FlowWithContext[EventEnvelope[AnyRef], ProjectionContext, Done, ProjectionContext, NotUsed] =
          FlowWithContext[EventEnvelope[AnyRef], ProjectionContext]
            .via(ParallelUpdatesFlow[AnyRef](settings.parallelUpdates) {
              envelope =>
                if (!envelope.filtered) {
                  envelope.eventMetadata match {
                    case Some(replicatedEventMetadata: ReplicatedEventMetadata)
                        if replicatedEventMetadata.originReplica == settings.selfReplicaId =>
                      // skipping events originating from self replica (break cycle) is handled by filtering
                      // on the producer side, but for good measure
                      if (log.isTraceEnabled)
                        log.traceN(
                          "[{}] ignoring event from replica [{}] with self origin (pid [{}], seq_nr [{}])",
                          projectionKey,
                          remoteReplica.replicaId,
                          envelope.persistenceId,
                          envelope.sequenceNr)
                      Future.successful(Done)

                    case Some(replicatedEventMetadata: ReplicatedEventMetadata) =>
                      // the origin is another replica than remoteReplica when replicated indirectly
                      val replicationId = ReplicationId.fromString(envelope.persistenceId)
                      val destinationReplicaId = replicationId.withReplica(settings.selfReplicaId)
                      val entityRef =
                        entityRefFactory(destinationReplicaId.entityId).asInstanceOf[EntityRef[PublishedEvent]]
                      if (log.isTraceEnabled) {
                        log.traceN(
                          "[{}] forwarding event originating on dc [{}] to [{}] (origin seq_nr [{}]): [{}]",
                          projectionKey,
                          replicatedEventMetadata.originReplica,
                          destinationReplicaId.persistenceId.id,
                          replicatedEventMetadata.originSequenceNr,
                          replicatedEventMetadata.version)
                      }
                      val askResult = entityRef.ask[Done](replyTo =>
                        PublishedEventImpl(
                          replicationId.persistenceId,
                          replicatedEventMetadata.originSequenceNr,
                          envelope.event,
                          envelope.timestamp,
                          Some(new ReplicatedPublishedEventMetaData(
                            replicatedEventMetadata.originReplica,
                            replicatedEventMetadata.version)),
                          Some(replyTo)))
                      askResult.failed.foreach(error =>
                        log.warnN(
                          "Failing replication stream [{}/{}] from [{}], event pid [{}], seq_nr [{}]",
                          projectionName,
                          projectionKey,
                          remoteReplica.replicaId.id,
                          envelope.persistenceId,
                          envelope.sequenceNr,
                          error))
                      askResult

                    case unexpected =>
                      throw new IllegalArgumentException(
                        s"Got unexpected type of event envelope metadata: ${unexpected.getClass} (pid [${envelope.persistenceId}], seq_nr [${envelope.sequenceNr}]" +
                        ", is the remote entity really a Replicated Event Sourced Entity?")
                  }
                } else {
                  // Events excluded by the origin filter on the sending side have no payload and end up here
                  if (log.isTraceEnabled)
                    log.traceN(
                      "[{}] ignoring filtered event from replica [{}] (pid [{}], seq_nr [{}])",
                      projectionKey,
                      remoteReplica.replicaId,
                      envelope.persistenceId,
                      envelope.sequenceNr)
                  Future.successful(Done)
                }
            })

        val sourceProvider = EventSourcedProvider.eventsBySlices[AnyRef](
          system,
          eventsBySlicesQuery,
          eventsBySlicesQuery.streamId,
          sliceRange.min,
          sliceRange.max)
        ProjectionBehavior(settings.projectionProvider(projectionId, sourceProvider, replicationFlow, system))
      }, replicationDaemonProcessSettings(remoteReplica), Some(ProjectionBehavior.Stop))
  }

}
