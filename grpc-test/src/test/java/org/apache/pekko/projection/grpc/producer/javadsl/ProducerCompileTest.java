/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2022-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.producer.javadsl;

import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.grpc.javadsl.ServiceHandler;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.persistence.query.typed.EventEnvelope;
import org.apache.pekko.projection.grpc.producer.EventProducerSettings;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public class ProducerCompileTest {
  public static void start(ActorSystem<?> system) {
    Transformation asyncTransformation =
        Transformation.empty()
            .registerAsyncMapper(
                Integer.class,
                event ->
                    CompletableFuture.completedFuture(
                        Optional.of(Integer.valueOf(event * 2).toString())))
            .registerAsyncOrElseMapper(
                event -> CompletableFuture.completedFuture(Optional.of(event.toString())));
    Transformation transformation =
        Transformation.empty()
            .registerMapper(
                Integer.class, event -> Optional.of(Integer.valueOf(event * 2).toString()))
            .registerOrElseMapper(event -> Optional.of(event.toString()));
    Transformation lowLevel =
        Transformation.empty()
            .registerAsyncEnvelopeMapper(
                Integer.class,
                envelope -> CompletableFuture.completedFuture(envelope.getOptionalEvent()))
            .registerAsyncEnvelopeOrElseMapper(
                envelope -> CompletableFuture.completedFuture(Optional.empty()));

    java.util.function.Function<EventEnvelope<?>, Optional<Integer>> idLength =
        envelope -> Optional.of(envelope.persistenceId().length());
    Transformation synchronousEnvelope =
        transformation
            .registerEnvelopeMapper(String.class, EventEnvelope::getOptionalEvent)
            .<Long, Number>registerEnvelopeMapper(Long.class, idLength);

    EventProducerSource source =
        new EventProducerSource(
                "ShoppingCart", "cart", synchronousEnvelope, EventProducerSettings.create(system))
            .withProducerFilter((EventEnvelope<Integer> env) -> env.event().doubleValue() > 0.0);

    EventProducerSource topicSource =
        new EventProducerSource(
                "ShoppingCart", "cart", transformation, EventProducerSettings.create(system))
            .withTopicProducerFilter("shop/+/cart");

    Function<HttpRequest, CompletionStage<HttpResponse>> eventProducerService =
        EventProducer.grpcServiceHandler(system, source);
    Function<HttpRequest, CompletionStage<HttpResponse>> eventProducerServiceWithMultiple =
        EventProducer.grpcServiceHandler(system, Set.of(topicSource));

    @SuppressWarnings("unchecked")
    Function<HttpRequest, CompletionStage<HttpResponse>> service =
        ServiceHandler.concatOrNotFound(eventProducerService);

    CompletionStage<ServerBinding> bound =
        Http.get(system).newServerAt("127.0.0.1", 8080).bind(service);
  }

  // functions, predicates and collections that are declared with a subtype or a supertype of what
  // the API asks for are accepted
  public static void pretypedArguments(
      ActorSystem<?> system, EventProducerInterceptor interceptor) {
    java.util.function.Function<Number, CompletableFuture<Optional<String>>> asyncMapper =
        event -> CompletableFuture.completedFuture(Optional.of(event.toString()));
    java.util.function.Function<Number, Optional<String>> mapper =
        event -> Optional.of(event.toString());
    java.util.function.Function<EventEnvelope<?>, CompletableFuture<Optional<String>>>
        asyncEnvelopeMapper =
            envelope -> CompletableFuture.completedFuture(Optional.of(envelope.persistenceId()));
    java.util.function.Function<Object, CompletableFuture<Optional<String>>> asyncOrElseMapper =
        event -> CompletableFuture.completedFuture(Optional.of(event.toString()));
    java.util.function.Function<Object, Optional<String>> orElseMapper =
        event -> Optional.of(event.toString());
    java.util.function.Function<Object, CompletableFuture<Optional<String>>>
        asyncEnvelopeOrElseMapper =
            envelope -> CompletableFuture.completedFuture(Optional.<String>empty());

    Transformation transformation =
        Transformation.empty()
            .<Integer, CharSequence>registerAsyncMapper(Integer.class, asyncMapper)
            .<Long, CharSequence>registerMapper(Long.class, mapper)
            .<Short, CharSequence>registerAsyncEnvelopeMapper(Short.class, asyncEnvelopeMapper)
            .registerAsyncOrElseMapper(asyncOrElseMapper)
            .registerOrElseMapper(orElseMapper)
            .registerAsyncEnvelopeOrElseMapper(asyncEnvelopeOrElseMapper);

    java.util.function.Predicate<Object> producerFilter = envelope -> true;
    EventProducerSource source =
        new EventProducerSource(
                "ShoppingCart", "cart", transformation, EventProducerSettings.create(system))
            .<Integer>withProducerFilter(producerFilter);

    Optional<EventProducerInterceptor> pretypedInterceptor = Optional.of(interceptor);
    Function<HttpRequest, CompletionStage<HttpResponse>> service =
        EventProducer.grpcServiceHandler(system, Set.of(source), pretypedInterceptor);
    Optional<? extends EventProducerInterceptor> wildcardInterceptor = pretypedInterceptor;
    Function<HttpRequest, CompletionStage<HttpResponse>> wildcardService =
        EventProducer.grpcServiceHandler(system, Set.of(source), wildcardInterceptor);
  }

  public static EventProducerSource snapshotSource(ActorSystem<?> system) {
    java.util.function.Function<Number, String> transform = count -> "cart restored: " + count;
    return new EventProducerSource(
            "ShoppingCart",
            "cart-restored",
            Transformation.identity(),
            EventProducerSettings.create(
                system.settings().config().getConfig("pekko.projection.grpc.producer")),
            envelope -> true)
        .withStartingFromSnapshots((Integer count) -> "cart restored: " + count)
        .<Integer, CharSequence>withStartingFromSnapshots(transform)
        .withProducerFilter((EventEnvelope<String> envelope) -> !envelope.event().isEmpty());
  }
}
