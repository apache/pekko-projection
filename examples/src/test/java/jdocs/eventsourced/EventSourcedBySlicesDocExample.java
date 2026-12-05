/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package jdocs.eventsourced;

import java.util.List;
// #initialQueryOffset
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
// #initialQueryOffset
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
// #eventsBySlicesSourceProvider
import org.apache.pekko.japi.Pair;
import org.apache.pekko.persistence.query.Offset;
import org.apache.pekko.persistence.query.typed.EventEnvelope;
import org.apache.pekko.projection.eventsourced.javadsl.EventSourcedProvider;
import org.apache.pekko.projection.javadsl.SourceProvider;

// #eventsBySlicesSourceProvider
// #initialQueryOffset
import org.apache.pekko.persistence.query.PersistenceQuery;
import org.apache.pekko.persistence.query.typed.javadsl.EventsBySliceQuery;

// #initialQueryOffset

public interface EventSourcedBySlicesDocExample {

  public static class R2dbcReadJournal {
    public static String Identifier() {
      return "pekko.persistence.r2dbc.query";
    }
  }

  public static void illustrateEventsSlicesSourceProvider() {

    ActorSystem<Void> system = ActorSystem.create(Behaviors.empty(), "Example");

    // #eventsBySlicesSourceProvider
    // Slit the slices into 4 ranges
    int numberOfSliceRanges = 4;
    List<Pair<Integer, Integer>> sliceRanges =
        EventSourcedProvider.sliceRanges(
            system, R2dbcReadJournal.Identifier(), numberOfSliceRanges);

    // Example of using the first slice range
    int minSlice = sliceRanges.get(0).first();
    int maxSlice = sliceRanges.get(0).second();
    String entityType = "MyEntity";

    SourceProvider<Offset, EventEnvelope<ShoppingCart.Event>> sourceProvider =
        EventSourcedProvider.eventsBySlices(
            system, R2dbcReadJournal.Identifier(), entityType, minSlice, maxSlice);
    // #eventsBySlicesSourceProvider

  }

  // #initialQueryOffset
  public static SourceProvider<Offset, EventEnvelope<ShoppingCart.Event>> withInitialOffset(
      ActorSystem<?> system, String entityType, int minSlice, int maxSlice, Offset initialOffset) {
    EventsBySliceQuery query =
        PersistenceQuery.get(system)
            .getReadJournalFor(EventsBySliceQuery.class, R2dbcReadJournal.Identifier());
    Supplier<CompletableFuture<Offset>> readInitialOffset =
        () -> CompletableFuture.completedFuture(initialOffset);
    return EventSourcedProvider.eventsBySlices(
        system, query, entityType, minSlice, maxSlice, readInitialOffset);
  }
  // #initialQueryOffset
}
