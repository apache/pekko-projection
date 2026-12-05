<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Changes from Durable State

A typical source for Projections is the change stored with @apidoc[DurableStateBehavior$] in @extref:[Apache Pekko Persistence](pekko:typed/durable-state/persistence.html). Durable state changes can be @extref:[tagged](pekko:typed/durable-state/persistence.html#tagging) and then
consumed with the @extref:[changes query](pekko:durable-state/persistence-query.html#using-query-with-pekko-projections).

Apache Pekko Projections has integration with `changes`, which is described here.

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
