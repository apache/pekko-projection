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

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.ProjectionContext
import pekko.stream.ActorAttributes
import pekko.stream.Supervision
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.FlowWithContext

import scala.concurrent.Future

/**
 * INTERNAL API
 */
@InternalApi
private[pekko] object ParallelUpdatesFlow {
  def apply[T](parallelism: Int)(update: EventEnvelope[T] => Future[Done])
      : Flow[(EventEnvelope[T], ProjectionContext), (Done, ProjectionContext), NotUsed] =
    FlowWithContext[EventEnvelope[T], ProjectionContext]
      .mapAsyncPartitioned(parallelism)(_.persistenceId)((envelope, _) => update(envelope))
      // Resuming here would drop a failed update and permit a later offset to be stored.
      .withAttributes(ActorAttributes.supervisionStrategy(Supervision.stoppingDecider))
      .asFlow
}
