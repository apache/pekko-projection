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

package org.apache.pekko.projection.grpc.producer.javadsl;

import java.util.Optional;

import org.apache.pekko.Done;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.grpc.GrpcClientSettings;
import org.apache.pekko.grpc.javadsl.MetadataBuilder;
import org.apache.pekko.persistence.query.Offset;
import org.apache.pekko.persistence.query.typed.EventEnvelope;
import org.apache.pekko.persistence.r2dbc.query.javadsl.R2dbcReadJournal;
import org.apache.pekko.projection.ProjectionBehavior;
import org.apache.pekko.projection.ProjectionId;
import org.apache.pekko.projection.eventsourced.javadsl.EventSourcedProvider;
import org.apache.pekko.projection.grpc.producer.EventProducerSettings;
import org.apache.pekko.projection.javadsl.SourceProvider;
import org.apache.pekko.projection.r2dbc.javadsl.R2dbcProjection;

public class EventProducerPushCompileTest {

  public static ActorRef<ProjectionBehavior.Command> initProducer(ActorContext<Done> context) {
    // #producerSetup
    ActorSystem<?> system = context.getSystem();

    GrpcClientSettings grpcClientSettings =
        GrpcClientSettings.connectToServiceAt("consumer.example.com", 8080, system);

    EventProducerPush<String> eventProducer =
        EventProducerPush.create(
            "producer-id",
            new EventProducerSource(
                "entityTypeName",
                "stream-id",
                Transformation.identity(),
                EventProducerSettings.create(system)),
            grpcClientSettings);

    SourceProvider<Offset, EventEnvelope<String>> eventSource =
        EventSourcedProvider.eventsBySlices(
            system, R2dbcReadJournal.Identifier(), "entityTypeName", 0, 1023);

    ActorRef<ProjectionBehavior.Command> projection =
        context.spawn(
            ProjectionBehavior.create(
                R2dbcProjection.atLeastOnceFlow(
                    ProjectionId.of("producer", "0-1023"),
                    Optional.empty(),
                    eventSource,
                    eventProducer.handler(system),
                    system)),
            "producer");
    // #producerSetup
    return projection;
  }

  public static EventProducerPush<String> withMetadata(
      EventProducerSource source, GrpcClientSettings grpcClientSettings) {
    return EventProducerPush.create(
        "producer-id",
        source,
        new MetadataBuilder().addText("secret", "password").build(),
        grpcClientSettings);
  }
}
