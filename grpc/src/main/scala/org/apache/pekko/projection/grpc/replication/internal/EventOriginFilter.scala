/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.replication.internal

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.typed.ReplicaId
import pekko.persistence.typed.internal.ReplicatedEventMetadata
import pekko.projection.grpc.internal.proto.ReplicaInfo

/**
 * INTERNAL API
 */
@InternalApi private[pekko] final class EventOriginFilter(selfReplicaId: ReplicaId) {

  /**
   * @param consumerReplicaInfo sent by the consumer, not defined for consumers that don't support indirect replication
   */
  def createFilter(consumerReplicaInfo: Option[ReplicaInfo]): EventEnvelope[?] => Boolean = {
    // In for example a star topology a replica is not connected to all other replicas, but should
    // be able to receive events indirectly via the replica that it is consuming from.
    //
    // Events originating from other replicas that the consumer is connected to are excluded
    // because the consumer will receive them directly from the other replica.
    // Events originating from the consumer replica itself are excluded (break the cycle).
    // Events originating from the producer replica are always included.
    val include: ReplicaId => Boolean = consumerReplicaInfo match {
      case Some(info) =>
        val exclude = (info.otherReplicaIds.toSet + info.replicaId).map(ReplicaId(_)) - selfReplicaId
        origin => !exclude(origin)
      case None =>
        // the consumer only accepts events that originate from the replica it is connected to
        origin => origin == selfReplicaId
    }

    { envelope =>
      // eventMetadata is not included in backtracking envelopes.
      // Events from backtracking are lazily loaded via `loadEvent` if needed.
      // Filter is done via `loadEvent` in that case.
      if (envelope.eventOption.isEmpty)
        true
      else
        envelope.eventMetadata match {
          case Some(meta: ReplicatedEventMetadata) =>
            include(meta.originReplica)
          case _ =>
            throw new IllegalArgumentException(
              s"Got an event without replication metadata, not supported (pid: ${envelope.persistenceId}, seq_nr: ${envelope.sequenceNr})")
        }
    }
  }

}
