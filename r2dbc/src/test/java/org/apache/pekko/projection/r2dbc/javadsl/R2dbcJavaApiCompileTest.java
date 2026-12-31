/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.projection.r2dbc.javadsl;

import io.r2dbc.spi.Readable;
import io.r2dbc.spi.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.pekko.Done;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.projection.ProjectionId;
import org.apache.pekko.projection.javadsl.AtLeastOnceProjection;
import org.apache.pekko.projection.javadsl.ExactlyOnceProjection;
import org.apache.pekko.projection.javadsl.GroupedProjection;
import org.apache.pekko.projection.javadsl.Handler;
import org.apache.pekko.projection.javadsl.SourceProvider;
import org.apache.pekko.projection.r2dbc.R2dbcProjectionSettings;

/**
 * Compile only. Verifies that the Java API accepts functions, suppliers and collections that are
 * declared with a subtype or a supertype of what the API asks for.
 */
public class R2dbcJavaApiCompileTest {

  static class MyHandler extends R2dbcHandler<String> {
    @Override
    public CompletionStage<Done> process(R2dbcSession session, String envelope) {
      return CompletableFuture.completedFuture(Done.getInstance());
    }
  }

  static class MyGroupedHandler extends R2dbcHandler<List<String>> {
    @Override
    public CompletionStage<Done> process(R2dbcSession session, List<String> envelopes) {
      return CompletableFuture.completedFuture(Done.getInstance());
    }
  }

  static class MyAsyncHandler extends Handler<String> {
    @Override
    public CompletionStage<Done> process(String envelope) {
      return CompletableFuture.completedFuture(Done.getInstance());
    }
  }

  static class MyGroupedAsyncHandler extends Handler<List<String>> {
    @Override
    public CompletionStage<Done> process(List<String> envelopes) {
      return CompletableFuture.completedFuture(Done.getInstance());
    }
  }

  public static void projections(
      ProjectionId projectionId,
      SourceProvider<Long, String> sourceProvider,
      ActorSystem<?> system) {
    Supplier<MyHandler> handler = MyHandler::new;
    Supplier<MyGroupedHandler> groupedHandler = MyGroupedHandler::new;
    Supplier<MyAsyncHandler> asyncHandler = MyAsyncHandler::new;
    Supplier<MyGroupedAsyncHandler> groupedAsyncHandler = MyGroupedAsyncHandler::new;

    ExactlyOnceProjection<Long, String> exactlyOnce =
        R2dbcProjection.exactlyOnce(
            projectionId, Optional.empty(), sourceProvider, handler, system);
    AtLeastOnceProjection<Long, String> atLeastOnce =
        R2dbcProjection.atLeastOnce(
            projectionId, Optional.empty(), sourceProvider, handler, system);
    AtLeastOnceProjection<Long, String> atLeastOnceAsync =
        R2dbcProjection.atLeastOnceAsync(
            projectionId, Optional.empty(), sourceProvider, asyncHandler, system);
    GroupedProjection<Long, String> grouped =
        R2dbcProjection.groupedWithin(
            projectionId, Optional.empty(), sourceProvider, groupedHandler, system);
    GroupedProjection<Long, String> groupedAsync =
        R2dbcProjection.groupedWithinAsync(
            projectionId, Optional.empty(), sourceProvider, groupedAsyncHandler, system);
  }

  public static R2dbcHandler<String> handlerFromFunction() {
    BiFunction<Object, CharSequence, CompletableFuture<Done>> process =
        (session, envelope) -> CompletableFuture.completedFuture(Done.getInstance());
    return R2dbcHandler.fromFunction(process);
  }

  public static R2dbcProjectionSettings settings(ActorSystem<?> system) {
    return R2dbcProjectionSettings.create(system)
        .withSchema("my_schema")
        .withTimeWindow(Duration.ofMinutes(5))
        .withEvictInterval(Duration.ofSeconds(10))
        .withDeleteInterval(Duration.ofMinutes(1))
        .withLogDbCallsExceeding(Duration.ofMillis(300));
  }

  public static void session(ActorSystem<?> system, R2dbcSession session, Statement statement) {
    // Readable is a supertype of Row, Integer is a subtype of Number
    Function<Readable, Integer> mapRow = row -> row.get(0, Integer.class);
    CompletionStage<Optional<Number>> one = session.selectOne(statement, mapRow);
    CompletionStage<List<Number>> all = session.select(statement, mapRow);

    List<? extends Statement> statements = List.of(statement);
    CompletionStage<List<Long>> updated = session.update(statements);

    Function<Object, CompletableFuture<String>> useSession =
        s -> CompletableFuture.completedFuture("done");
    CompletionStage<String> result = R2dbcSession.withSession(system, useSession);
    CompletionStage<String> resultFromPath =
        R2dbcSession.withSession(system, "pekko.projection.r2dbc.connection-factory", useSession);
  }
}
