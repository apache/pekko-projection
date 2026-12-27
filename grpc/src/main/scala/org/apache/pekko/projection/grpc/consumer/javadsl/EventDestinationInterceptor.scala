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

package org.apache.pekko.projection.grpc.consumer.javadsl

import java.util.concurrent.CompletionStage

import org.apache.pekko
import pekko.Done
import pekko.annotation.ApiMayChange
import pekko.grpc.javadsl.Metadata

/**
 * Interceptor allowing for example authentication/authorization of incoming connections to an
 * [[EventProducerPushDestination]].
 *
 * @since 2.0.0
 */
@ApiMayChange
@FunctionalInterface
trait EventDestinationInterceptor {

  /**
   * Accepts the connection if the returned `CompletionStage` is completed successfully. The connection can be rejected by failing
   * it with, or by throwing, a [[org.apache.pekko.grpc.GrpcServiceException]].
   */
  def intercept(streamId: String, requestMetadata: Metadata): CompletionStage[Done]

}
