<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Events from Apache Pekko Persistence

A typical source for Projections is events stored with @apidoc[EventSourcedBehavior$] in @extref:[Apache Pekko Persistence](pekko:typed/persistence.html). Events can be @extref:[tagged](pekko:typed/persistence.html#tagging) and then
consumed with the @extref:[eventsByTag query](pekko:persistence-query.html#eventsbytag-and-currenteventsbytag).

Apache Pekko Projections has integration with `eventsByTag`, which is described here.

## Dependencies

To use the Event Sourced module of Apache Pekko Projections add the following dependency in your project:

@@dependency [sbt,Maven,Gradle] {
  group=org.apache.pekko
  artifact=pekko-projection-eventsourced_$scala.binary.version$
  version=$project.version$
}

Apache Pekko Projections require Pekko $pekko.version$ or later, see @ref:[Pekko version](overview.md#pekko-version).

@@project-info{ projectId="eventsourced" }

### Transitive dependencies

The table below shows `pekko-projection-eventsourced`'s direct dependencies and the second tab shows all libraries it depends on transitively.

@@dependencies{ projectId="eventsourced" }

## SourceProvider for eventsByTag

A @apidoc[SourceProvider] defines the source of the event envelopes that the `Projection` will process. A `SourceProvider`
for the `eventsByTag` query can be defined with the @apidoc[EventSourcedProvider$] like this:

Scala
:  @@snip [EventSourcedDocExample.scala](/examples/src/test/scala/docs/eventsourced/EventSourcedDocExample.scala) { #eventsByTagSourceProvider }

Java
:  @@snip [EventSourcedDocExample.java](/examples/src/test/java/jdocs/eventsourced/EventSourcedDocExample.java) { #eventsByTagSourceProvider }

This example is using the [Cassandra plugin for Apache Pekko Persistence](https://pekko.apache.org/docs/pekko-persistence-cassandra/current/read-journal.html),
but same code can be used for other Pekko Persistence plugins by replacing the `CassandraReadJournal.Identifier`.
For example the [JDBC plugin](https://pekko.apache.org/docs/pekko-persistence-jdbc/current/) can be used. You will
use the same plugin as you have configured for the write side that is used by the `EventSourcedBehavior`.

This source is consuming all events from the `ShoppingCart` `EventSourcedBehavior` that are tagged with `"cart-1"`.

The tags are assigned as described in @ref:[Tagging Events in EventSourcedBehavior](running.md#tagging-events-in-eventsourcedbehavior).

The @scala[`EventEnvelope[ShoppingCart.Event]`]@java[`EventEnvelope<ShoppingCart.Event>`] is what the `Projection`
handler will process. It contains the `Event` and additional meta data, such as the offset that will be stored
by the `Projection`. See @apidoc[pekko.projection.eventsourced.EventEnvelope] for full details of what the
envelope contains.

## Starting a slice query from snapshots

Use `EventSourcedProvider.eventsBySlicesStartingFromSnapshots` if your read journal supports that query
and your handler can rebuild its state from a snapshot. The Scala and Java APIs take a snapshot-to-event
function. For example, transform a cart snapshot into a “replace the cart contents” event, not a series of
“add item” events. A projection that needs every individual event should use the ordinary slice query instead.

On restart the provider passes the projection's stored offset to the journal, or `NoOffset` if none exists.
The journal selects the snapshots and subsequent events; choosing this provider does not enable snapshot writes.

If your journal implements `EventsBySliceStartingFromSnapshotsQuery` but not `EventsBySliceQuery`, call
`sliceRanges` and `sliceForPersistenceId` on the journal itself. In both Scala and Java, the corresponding
`EventSourcedProvider` helpers require `EventsBySliceQuery`.

The `pekko-persistence-r2dbc` read journal supports this query when
`pekko.persistence.r2dbc.query.start-from-snapshot.enabled` is `true`. The snapshot table must also have the columns
that are described in the migration guide of Pekko Persistence R2DBC. The R2DBC projection offset store accepts
the snapshots that this journal emits, even when their sequence numbers skip earlier events. If you use another
journal or offset store, check that the offset store accepts such snapshots.

## SourceProvider for eventsBySlices

A @apidoc[SourceProvider] defines the source of the event envelopes that the `Projection` will process. A `SourceProvider`
for the `eventsBySlices` query can be defined with the @apidoc[EventSourcedProvider$] like this:

Scala
:  @@snip [EventSourcedDocExample.scala](/examples/src/test/scala/docs/eventsourced/EventSourcedDocExample.scala) { #eventsBySlicesSourceProvider }

Java
:  @@snip [EventSourcedDocExample.java](/examples/src/test/java/jdocs/eventsourced/EventSourcedBySlicesDocExample.java) { #eventsBySlicesSourceProvider }

This example is using the @extref:[R2DBC plugin for Apache Pekko Persistence](pekko-persistence-r2dbc:query.html).
You will use the same plugin as you have configured for the write side that is used by the `EventSourcedBehavior`.

This source is consuming all events from the `ShoppingCart` `EventSourcedBehavior` for the given slice range. In a production application, you would need to start as many instances as the number of slice ranges. That way you consume the events from all entities.

The @scala[`EventEnvelope[ShoppingCart.Event]`]@java[`EventEnvelope<ShoppingCart.Event>`] is what the `Projection`
handler will process. It contains the `Event` and additional meta data, such as the offset that will be stored
by the `Projection`. See @apidoc[pekko.persistence.query.typed.EventEnvelope] for full details of what the
envelope contains.

### Starting without a saved offset

Use the optional initial-offset supplier to choose a starting offset for the slice query when a projection
has no saved offset. The supplier is not called if a saved offset exists. It can run again if the projection
restarts before it has saved an offset, or after an offset is explicitly cleared. Supply a stable starting
offset if those attempts should start at the same point.

Pass the read journal query itself to the initial-offset overload. Resolve it with `PersistenceQuery`,
including your custom read-journal configuration if needed.

Scala
:  @@snip [EventSourcedDocExample.scala](/examples/src/test/scala/docs/eventsourced/EventSourcedDocExample.scala) { #initialQueryOffset }

Java
:  @@snip [EventSourcedBySlicesDocExample.java](/examples/src/test/java/jdocs/eventsourced/EventSourcedBySlicesDocExample.java) { #initialQueryOffset }

A failure to read the saved offset, or a failure from the supplier, fails that start attempt. The supplied
offset is a query-start hint, not a saved checkpoint or a promise to skip all earlier events. It does not
mark any events as processed or disable the read journal or projection's normal backtracking, replay, or
sequence validation. For example, with R2DBC a timestamp offset does not seed expected sequence numbers:
before any offset is stored, the offset store has no lower-bound timestamp (`latestTimestamp` starts at the epoch),
so an entity whose predecessor event is older than the backtracking window is rejected and restarts the projection
in a loop. With R2DBC, this API is therefore not suitable for skipping history of entities that are still active;
use a starting point that allows the necessary history to be read.

The supplier does not replace an existing checkpoint. Use @ref:[Projection management](management.md) for an
intentional change to a running projection's stored offset.
