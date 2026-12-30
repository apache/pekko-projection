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

package org.apache.pekko.projection.grpc.consumer.javadsl;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.apache.pekko.Done;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.grpc.GrpcServiceException;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.persistence.query.typed.EventEnvelope;
import org.apache.pekko.projection.grpc.consumer.ConsumerFilter;
import com.google.protobuf.Descriptors;
import io.grpc.Status;

public class EventProducerPushDestinationCompileTest {

  // just an empty dummy list for documentation
  private static final List<Descriptors.FileDescriptor> protoDescriptors = Collections.emptyList();

  public static void initConsumer(ActorSystem<?> system) {
    // #consumerSetup
    EventProducerPushDestination destination =
        EventProducerPushDestination.create("stream-id", protoDescriptors, system);

    CompletionStage<ServerBinding> bound =
        Http.get(system)
            .newServerAt("127.0.0.1", 8080)
            .bind(EventProducerPushDestination.grpcServiceHandler(destination, system));
    // #consumerSetup
  }

  public static EventProducerPushDestination withFilters(ActorSystem<?> system) {
    // #consumerFilters
    EventProducerPushDestination destination =
        EventProducerPushDestination.create("stream-id", protoDescriptors, system)
            .withConsumerFilters(
                List.of(
                    ConsumerFilter.excludeAll(),
                    new ConsumerFilter.IncludeTags(Collections.singleton("medium"))));
    // #consumerFilters
    return destination;
  }

  public static EventProducerPushDestination deserializeEvents(ActorSystem<?> system) {
    // #deserializeEvents
    EventProducerPushDestination destination =
        EventProducerPushDestination.create("stream-id", protoDescriptors, system)
            .withTransformation(
                Transformation.identity()
                    .registerOrElsePayloadMapper(envelope -> envelope.getOptionalEvent()));
    // #deserializeEvents
    return destination;
  }

  public static EventProducerPushDestination withTransformations(ActorSystem<?> system) {
    // #consumerTransformation
    EventProducerPushDestination destination =
        EventProducerPushDestination.create("stream-id", protoDescriptors, system)
            .withTransformationForOrigin(
                (originId, metadata) ->
                    Transformation.identity()
                        .registerPersistenceIdMapper(
                            system,
                            envelope ->
                                envelope.persistenceId().replace("originalPrefix", "newPrefix"))
                        .registerTagMapper(
                            String.class,
                            envelope -> {
                              Set<String> newTags = new HashSet<>(envelope.getTags());
                              newTags.add("origin-" + originId);
                              return newTags;
                            }));
    // #consumerTransformation
    return destination;
  }

  public static EventProducerPushDestination withInterceptor(ActorSystem<?> system) {
    // #consumerInterceptor
    EventProducerPushDestination destination =
        EventProducerPushDestination.create("stream-id", protoDescriptors, system)
            .withInterceptor(
                (streamId, metadata) -> {
                  if (metadata.getText("secret").equals(Optional.of("password")))
                    return CompletableFuture.completedFuture(Done.getInstance());
                  else throw new GrpcServiceException(Status.UNAUTHENTICATED);
                });
    // #consumerInterceptor
    return destination;
  }

  // functions and collections that have a more specific, or more general, type than what is needed
  public static EventProducerPushDestination withPretypedArguments(ActorSystem<?> system) {
    Function<EventEnvelope<?>, HashSet<String>> tags = envelope -> new HashSet<>();
    Function<EventEnvelope<?>, String> persistenceId = EventEnvelope::persistenceId;
    Function<Object, Optional<String>> payload = event -> Optional.of(event.toString());
    Function<EventEnvelope<?>, Optional<Integer>> envelopePayload =
        envelope -> Optional.of(envelope.persistenceId().length());
    Transformation transformation =
        Transformation.identity()
            .registerTagMapper(String.class, tags)
            .registerPersistenceIdMapper(system, persistenceId)
            .<Long, CharSequence>registerMapper(Long.class, payload)
            .<Integer, Number>registerEnvelopeMapper(Integer.class, envelopePayload)
            .registerOrElsePayloadMapper(envelopePayload);

    BiFunction<Object, Object, Transformation> forOrigin = (originId, metadata) -> transformation;
    List<ConsumerFilter.ExcludeTags> filters =
        List.of(new ConsumerFilter.ExcludeTags(Collections.singleton("small")));

    return EventProducerPushDestination.create("stream-id", protoDescriptors, system)
        .withTransformationForOrigin(forOrigin)
        .withConsumerFilters(filters);
  }
}
