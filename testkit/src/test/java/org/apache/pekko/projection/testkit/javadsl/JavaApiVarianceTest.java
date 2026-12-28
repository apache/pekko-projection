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

package org.apache.pekko.projection.testkit.javadsl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.pekko.Done;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.projection.OffsetVerification;
import org.apache.pekko.projection.ProjectionId;
import org.apache.pekko.projection.internal.ManagementState;
import org.apache.pekko.projection.javadsl.Handler;
import org.apache.pekko.stream.javadsl.Source;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Verifies that the Java API accepts functions, suppliers and handlers that are declared with a
 * subtype or supertype of the type parameters of the projection.
 */
public class JavaApiVarianceTest {

  private static ActorTestKit testKit;
  private static ProjectionTestKit projectionTestKit;

  @BeforeAll
  static void setup() {
    testKit = ActorTestKit.create();
    projectionTestKit = ProjectionTestKit.create(testKit.system());
  }

  @AfterAll
  static void teardown() {
    testKit.shutdownTestKit();
  }

  static final class RecordingHandler extends Handler<Integer> {
    final List<Integer> processed = new CopyOnWriteArrayList<>();

    @Override
    public CompletionStage<Done> process(Integer envelope) {
      processed.add(envelope);
      return CompletableFuture.completedFuture(Done.getInstance());
    }
  }

  static final class RecordingOffsetStore implements TestOffsetStore<Integer> {
    private final List<Pair<ProjectionId, Integer>> offsets = new CopyOnWriteArrayList<>();

    @Override
    public Optional<Integer> lastOffset() {
      return offsets.isEmpty()
          ? Optional.empty()
          : Optional.of(offsets.get(offsets.size() - 1).second());
    }

    @Override
    public List<Pair<ProjectionId, Integer>> allOffsets() {
      return new ArrayList<>(offsets);
    }

    @Override
    public CompletionStage<Optional<Integer>> readOffsets() {
      return CompletableFuture.completedFuture(lastOffset());
    }

    @Override
    public CompletionStage<Done> saveOffset(ProjectionId projectionId, Integer offset) {
      offsets.add(Pair.create(projectionId, offset));
      return CompletableFuture.completedFuture(Done.getInstance());
    }

    @Override
    public CompletionStage<Optional<ManagementState>> readManagementState(
        ProjectionId projectionId) {
      return CompletableFuture.completedFuture(Optional.empty());
    }

    @Override
    public CompletionStage<Done> savePaused(ProjectionId projectionId, boolean paused) {
      return CompletableFuture.completedFuture(Done.getInstance());
    }
  }

  @Test
  public void testKitAcceptsPretypedFunctionsAndSuppliers() {
    RecordingHandler handler = new RecordingHandler();
    RecordingOffsetStore offsetStore = new RecordingOffsetStore();

    // all of these are declared with a subtype or a supertype of what the API asks for
    Supplier<RecordingHandler> handlerSupplier = () -> handler;
    Supplier<RecordingOffsetStore> offsetStoreSupplier = () -> offsetStore;
    Function<Number, Integer> extractOffset = Number::intValue;
    Function<Object, Long> extractCreationTime = envelope -> 0L;
    Function<Number, OffsetVerification> verifyOffset =
        offset -> OffsetVerification.verificationSuccess();
    BiFunction<Number, Number, Boolean> startSourceFrom =
        (lastOffset, offset) -> offset.intValue() <= lastOffset.intValue();

    TestSourceProvider<Integer, Integer> sourceProvider =
        TestSourceProvider.<Integer, Integer>create(Source.from(List.of(1, 2, 3)), extractOffset)
            .withExtractCreationTimeFunction(extractCreationTime)
            .withOffsetVerification(verifyOffset)
            .withStartSourceFrom(startSourceFrom);

    TestProjection<Integer, Integer> projection =
        TestProjection.create(
                ProjectionId.of("pretyped-arguments", "00"), sourceProvider, handlerSupplier)
            .withOffsetStoreFactory(offsetStoreSupplier);

    projectionTestKit.run(
        projection,
        () -> {
          assertEquals(List.of(1, 2, 3), handler.processed);
          assertEquals(Optional.of(3), offsetStore.lastOffset());
        });
  }

  @Test
  public void handlerFromFunctionAcceptsPretypedFunction() {
    List<Object> processed = new CopyOnWriteArrayList<>();
    // consumes a supertype of the envelope and returns a subtype of CompletionStage
    Function<Object, CompletableFuture<Done>> process =
        envelope -> {
          processed.add(envelope);
          return CompletableFuture.completedFuture(Done.getInstance());
        };
    Handler<Integer> handler = Handler.fromFunction(process);

    TestProjection<Integer, Integer> projection =
        TestProjection.create(
            ProjectionId.of("pretyped-handler-function", "00"),
            TestSourceProvider.<Integer, Integer>create(
                Source.from(List.of(1, 2, 3)), envelope -> envelope),
            () -> handler);

    projectionTestKit.run(projection, () -> assertEquals(List.<Object>of(1, 2, 3), processed));
  }
}
