<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Changes from Durable State

A typical source for Projections is the change stored with @apidoc[DurableStateBehavior$] in @extref:[Apache Pekko Persistence](pekko:typed/durable-state/persistence.html). Durable state changes can be consumed in a Projection with
`changesByTag`, `changesBySlices` or `eventsBySlices` queries, which are described here.

@@@ note { title=Alternative }
When using the R2DBC plugin an alternative to using a Projection is to @extref:[store the query representation](pekko-persistence-r2dbc:durable-state-store.html#storing-query-representation) directly from the write side.
@@@

## Dependencies

To use the Durable State module of Apache Pekko Projections, add the following dependency in your project:

@@dependency [sbt,Maven,Gradle] {
  group=org.apache.pekko
  artifact=pekko-projection-durable-state_$scala.binary.version$
  version=$project.version$
}

Apache Pekko Projections requires Pekko $pekko.version$ or later, see @ref:[Pekko version](overview.md#pekko-version).

@@project-info{ projectId="durable-state" }

### Transitive dependencies

The table below shows the `pekko-projection-durable-state` direct dependencies.The second tab shows all libraries it depends on transitively.

@@dependencies{ projectId="durable-state" }

## SourceProvider for changesByTag

A @apidoc[SourceProvider] defines the source of the envelopes that the `Projection` will process. A `SourceProvider`
for the `changes` query can be defined with the @apidoc[DurableStateSourceProvider$] like this:

Scala
:  @@snip [DurableStateStoreDocExample.scala](/examples/src/test/scala/docs/state/DurableStateStoreDocExample.scala) { #changesByTagSourceProvider }

Java
:  @@snip [DurableStateStoreDocExample.java](/examples/src/test/java/jdocs/state/DurableStateStoreDocExample.java) { #changesByTagSourceProvider }

This example is using the [DurableStateStore JDBC plugin for Apache Pekko Persistence](https://pekko.apache.org/docs/pekko-persistence-jdbc/current/durable-state-store.html).
You will use the same plugin that you configured for the write side. The one that is used by the `DurableStateBehavior`.

This source is consuming all the changes from the `Account` `DurableStateBehavior` that are tagged with `"bank-accounts-1"`. In a production application, you would need to start as many instances as the number of different tags you used. That way you consume the changes from all entities.

The @scala[`DurableStateChange[AccountEntity.Account]`]@java[`DurableStateChange<AccountEntity.Account>`] is what the `Projection`
handler will process. It contains the `State` and additional meta data, such as the offset that will be stored
by the `Projection`. See @apidoc[pekko.persistence.query.DurableStateChange] for full details of what it contains.

## SourceProvider for changesBySlices

A @apidoc[SourceProvider] defines the source of the envelopes that the `Projection` will process. A `SourceProvider`
for the `changesBySlices` query can be defined with the @apidoc[DurableStateSourceProvider$] like this:

Scala
:  @@snip [DurableStateStoreDocExample.scala](/examples/src/test/scala/docs/state/DurableStateStoreDocExample.scala) { #changesBySlicesSourceProvider }

Java
:  @@snip [DurableStateStoreBySlicesDocExample.java](/examples/src/test/java/jdocs/state/DurableStateStoreBySlicesDocExample.java) { #changesBySlicesSourceProvider }

Both calls use the ID of the @extref:[R2DBC durable state store](pekko-persistence-r2dbc:durable-state-store.html),
not the event journal's query plugin. If the writing `DurableStateBehavior` uses a custom store, use its plugin ID instead.

This source is consuming all the changes from the `Account` `DurableStateBehavior` for the given slice range. In a production application, you would need to start as many instances as the number of slice ranges. That way you consume the changes from all entities.

The @scala[`DurableStateChange[AccountEntity.Account]`]@java[`DurableStateChange<AccountEntity.Account>`] is what the `Projection`
handler will process. It contains the `State` and additional meta data, such as the offset that will be stored
by the `Projection`. See @apidoc[pekko.persistence.query.DurableStateChange] for full details of what it contains.

## SourceProvider for eventsBySlices

An alternative to the @apidoc[pekko.persistence.query.DurableStateChange] emitted by `changesBySlices` is to store an
additional change event when the state is updated or deleted. Those events are stored in the event journal and can
therefore be used with the @ref:[SourceProvider for eventsBySlices](eventsourced.md#sourceprovider-for-eventsbyslices).

Compared to `changesBySlices` the advantages of `eventsBySlices` are:

* it can be used with @ref:[Pekko Projection gRPC](grpc.md) for asynchronous event based service-to-service communication
* it has support for @extref:[publishing events for lower latency](pekko-persistence-r2dbc:query.html#publish-events-for-lower-latency-of-eventsbyslices)
* change events can represent smaller deltas than the full state
* all individual change events are received by the consumer, not only the latest as is the case for `changesBySlices`

The disadvantage is that the events must be stored in addition to the latest state.

You create the change events by defining a `ChangeEventHandler` in the `DurableStateBehavior`:

Scala
:  @@snip [DurableStateChangeEventDocExample.scala](/examples/src/test/scala/docs/state/DurableStateChangeEventDocExample.scala) { #changeEventHandler }

Java
:  @@snip [DurableStateChangeEventDocExample.java](/examples/src/test/java/jdocs/state/DurableStateChangeEventDocExample.java) { #changeEventHandler }

In this example the events represent deltas of the state changes, and are created from the command. In addition to the
command the `updateHandler` is given the previous state and the new updated state as parameters. If you want to keep it
simple you can use the full state as the change event.

@@@ note

The `updateHandler` and `deleteHandler` are invoked after the ordinary command handler. If the state is mutable and
modified by the command handler, the previous state parameter of the `updateHandler` will also include the modification,
since it's the same instance. If that is a problem you need to use immutable state and create a new state instance when
modifying it in the command handler.

@@@

The durable state store plugin must support change events, otherwise the actor fails to start. They are supported by the
@extref:[R2DBC plugin](pekko-persistence-r2dbc:durable-state-store.html#change-events). See also
@extref:[Change events in the Pekko documentation](pekko:typed/durable-state/persistence.html#change-events).

The change events are only used for the Projections and are not the source for the `DurableStateBehavior` state, as they
would be with `EventSourcedBehavior`. Therefore, you might not be interested in keeping old events for too long. The
events are not automatically removed when the Durable State is deleted. For deletion of the events you can use the
@extref:[cleanup tool](pekko-persistence-r2dbc:cleanup.html#event-sourced-cleanup-tool).
