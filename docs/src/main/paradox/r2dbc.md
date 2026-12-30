<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Offset in a relational DB with R2DBC

The @apidoc[R2dbcProjection$] has support for storing the offset in a relational database using R2DBC via @extref:[Apache Pekko Persistence R2DBC](pekko-persistence-r2dbc:overview.html).

The source of the envelopes is from a `SourceProvider`, which can be:

* events from Event Sourced entities via the @ref:[SourceProvider for eventsBySlices](eventsourced.md#sourceprovider-for-eventsbyslices) with the @extref:[eventsBySlices query](pekko-persistence-r2dbc:query.html#eventsbyslices)
* state changes for Durable State entities via the @ref:[SourceProvider for changesBySlices](durable-state.md#sourceprovider-for-changesbyslices) with the @extref:[changesBySlices query](pekko-persistence-r2dbc:query.html#changesbyslices)
* any other `SourceProvider` with supported @ref:[offset types](#offset-types)

A @apidoc[R2dbcHandler] receives a @apidoc[pekko.projection.*.R2dbcSession] instance and an envelope. The
`R2dbcSession` provides the means to access an open R2DBC connection that can be used to process the envelope.
The target database operations can be run in the same transaction as the storage of the offset, which means
that @ref:[exactly-once](#exactly-once) processing semantics is supported. It also offers
@ref:[at-least-once](#at-least-once) semantics.

## Dependencies

To use the R2DBC module of Apache Pekko Projections add the following dependency in your project:

@@dependency [Maven,sbt,Gradle] {
group=org.apache.pekko
artifact=pekko-projection-r2dbc_$scala.binary.version$
version=$project.version$
group2=org.apache.pekko
artifact2=pekko-persistence-r2dbc_$scala.binary.version$
version2=$pekko.r2dbc.version$
}

Apache Pekko Projections R2DBC depends on Pekko $pekko.version$ or later, and note that it is important that all `pekko-*`
dependencies are in the same version, so it is recommended to depend on them explicitly to avoid problems
with transient dependencies causing an unlucky mix of versions.

@@project-info{ projectId="r2dbc" }


### Transitive dependencies

The table below shows `pekko-projection-r2dbc`'s direct dependencies, and the second tab shows all libraries it depends on transitively.

@@dependencies{ projectId="r2dbc" }

## Schema

The `projection_offset_store`, `projection_timestamp_offset_store` and `projection_management` tables
need to be created in the configured database:

PostgreSQL
:  @@snip [PostgreSQL Schema](/r2dbc-int-test/ddl-scripts/create_tables_postgres.sql)

YugaByte
:  @@snip [YugaByte Schema](/r2dbc-int-test/ddl-scripts/create_tables_yugabyte.sql)

MySQL
:  @@snip [MySQL Schema](/r2dbc-int-test/ddl-scripts/create_tables_mysql.sql)

MariaDB
:  @@snip [MySQL Schema](/r2dbc-int-test/ddl-scripts/create_tables_mysql.sql)

H2
:  The tables are created automatically, see @ref:[H2](#h2).

### MariaDB

MariaDB 10.11 or later is supported with the `mariadb` dialect and the `org.mariadb:r2dbc-mariadb` driver, see
@extref:[MariaDB in Apache Pekko Persistence R2DBC](pekko-persistence-r2dbc:getting-started.html#mariadb) for how to
configure the connection and the driver dependency.

The offset store uses the same tables as MySQL. The MariaDB driver doesn't support `java.time.Instant`, so the
connection factory of Apache Pekko Persistence R2DBC binds and reads timestamps as `LocalDateTime` in UTC, with a UTC
database session. The same applies to the statements of an `R2dbcHandler` that run on the `R2dbcSession`.

### H2

With the `h2` dialect the database runs in the same JVM process, see
@extref:[H2 in Apache Pekko Persistence R2DBC](pekko-persistence-r2dbc:getting-started.html#h2) for how to configure the
connection and the H2 dependencies.

Like the persistence plugins, a projection creates the offset store tables of its own `offset-store` settings when it is
first used, so no schema script is needed. That includes the `schema` and table names of the projection settings and a
separate `use-connection-factory`. The `projection_offset_store` table is not created when `offset-table` is set to
`""`. The tables are not created when the connection is configured with an H2 `url`.

The database calls of the projection run on the `h2.use-dispatcher` of the connection factory, since the H2 driver
blocks. That includes the `R2dbcHandler` and the methods of the `R2dbcSession`. A statement that is run in a callback of
a previous one is run by the thread of that callback, so use the same dispatcher for the callbacks:
@scala[the `ec` of the `R2dbcSession`, for example `session.updateOne(stmt1).flatMap(_ => session.updateOne(stmt2))(session.ec)`]@java[pass the dispatcher to the `Async` methods of the `CompletionStage`, for example `thenComposeAsync(fn, executor)`].

## Configuration

By default, `pekko-projection-r2dbc` uses the same connection pool and `dialect` as `pekko-persistence-r2dbc`, see
@extref:[Connection configuration](pekko-persistence-r2dbc:config.html#connection-configuration).

### Reference configuration

The following can be overridden in your `application.conf` for the Projection specific settings:

@@snip [reference.conf](/r2dbc/src/main/resources/reference.conf) {#projection-config}

## Running with Sharded Daemon Process

The Sharded Daemon Process can be used to distribute `n` instances of a given Projection across the cluster.
Therefore, it's important that each Projection instance consumes a subset of the stream of envelopes.

When using `eventsBySlices` the initialization code looks like this:

Scala
:  @@snip [R2dbcProjectionDocExample.scala](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala) { #initProjections }

Java
:  @@snip [R2dbcProjectionDocExample.java](/r2dbc/src/test/java/jdocs/home/projection/R2dbcProjectionDocExample.java) { #initProjections }

The @ref:[`ShoppingCartHandler` is shown below](#handler).

This starts 4 Projection instances. The slice ranges are calculated from the current number of instances, so the number
of Projection instances can be changed at runtime by sending a `ChangeNumberOfProcesses` command to the `ActorRef` that
`initWithContext` returns, as described in the @extref:[Sharded Daemon Process documentation](pekko:typed/cluster-sharded-daemon-process.html#dynamic-scaling-of-number-of-workers).

There are alternative ways of running the `ProjectionBehavior` as described in @ref:[Running a Projection](running.md), but note that when using the R2DBC plugin as `SourceProvider` it is recommended to use `eventsBySlices` and not `eventsByTag`.

## Slices

The `SourceProvider` for Event Sourced actors has historically been using `eventsByTag` but the R2DBC plugin is
instead providing `eventsBySlices` as an improved solution.

The usage of `eventsByTag` for Projections has the drawback that the number of tags must be decided
up-front and can't easily be changed afterwards. Starting with too many tags means much overhead since
many projection instances would be running on each node in a small Pekko Cluster. Each projection instance
polling the database periodically. Starting with too few tags means that it can't be scaled later to more
Pekko nodes.

With `eventsBySlices` more Projection instances can be added when needed and still reuse the offsets
for the previous slice distributions.

A slice is deterministically defined based on the persistence id. The purpose is to evenly distribute all
persistence ids over the slices. The `eventsBySlices` query is for a range of the slices. For example if
using 1024 slices and running 4 Projection instances the slice ranges would be 0-255, 256-511, 512-767, 768-1023.
Changing to 8 slice ranges means that the ranges would be 0-127, 128-255, 256-383, ..., 768-895, 896-1023.

However, when changing the number of slices the projections with the old slice distribution must be
stopped before starting new projections. The Sharded Daemon Process does that when the number of instances is changed at
runtime, see @ref:[Running with Sharded Daemon Process](#running-with-sharded-daemon-process). Otherwise, it can be
done with a full shutdown before deploying the new slice distribution, or by pausing (stopping) the projections with
@ref:[the management API](management.md).

When using `R2dbcProjection` together with the `EventSourcedProvider.eventsBySlices` the events will be delivered in
sequence number order without duplicates.

When using `R2dbcProjection` together with `DurableStateSourceProvider.changesBySlices` the changes will be delivered
in revision number order without duplicates.

## exactly-once

The offset is stored in the same transaction used for the user defined `handler`, which means exactly-once
processing semantics if the projection is restarted from previously stored offset.

Scala
:  @@snip [R2dbcProjectionDocExample.scala](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala) { #exactlyOnce }

Java
:  @@snip [R2dbcProjectionDocExample.java](/r2dbc/src/test/java/jdocs/home/projection/R2dbcProjectionDocExample.java) { #exactlyOnce }

The @ref:[`ShoppingCartHandler` is shown below](#handler).

## at-least-once

The offset is stored after the envelope has been processed and giving at-least-once processing semantics.
This means that if the projection is restarted from a previously stored offset some elements may be processed more
than once. Therefore, the @ref:[Handler](#handler) code must be idempotent.

Scala
:  @@snip [R2dbcProjectionDocExample.scala](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala) { #atLeastOnce }

Java
:  @@snip [R2dbcProjectionDocExample.java](/r2dbc/src/test/java/jdocs/home/projection/R2dbcProjectionDocExample.java) { #atLeastOnce }

The offset is stored after a time window, or limited by a number of envelopes, whatever happens first.
This window can be defined with `withSaveOffset` of the returned `AtLeastOnceProjection`.
The default settings for the window is defined in configuration section `pekko.projection.at-least-once`.
There is a performance benefit of not storing the offset too often, but the drawback is that there can be more
duplicates when the projection that will be processed again when the projection is restarted.

The @ref:[`ShoppingCartHandler` is shown below](#handler).

## groupedWithin

The envelopes can be grouped before processing, which can be useful for batch updates.

Scala
:  @@snip [R2dbcProjectionDocExample.scala](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala) { #grouped }

Java
:  @@snip [R2dbcProjectionDocExample.java](/r2dbc/src/test/java/jdocs/home/projection/R2dbcProjectionDocExample.java) { #grouped }

The envelopes are grouped within a time window, or limited by a number of envelopes, whatever happens first.
This window can be defined with `withGroup` of the returned `GroupedProjection`. The default settings for
the window is defined in configuration section `pekko.projection.grouped`.

When using `groupedWithin` the handler is a @scala[`R2dbcHandler[Seq[EventEnvelope[ShoppingCart.Event]]]`]@java[`R2dbcHandler<List<EventEnvelope<ShoppingCart.Event>>>`].
The @ref:[`GroupedShoppingCartHandler` is shown below](#grouped-handler).

The offset is stored in the same transaction used for the user defined `handler`, which means exactly-once
processing semantics if the projection is restarted from previously stored offset.

## Handler

It's in the @apidoc[R2dbcHandler] that you implement the processing of each envelope. It's essentially a consumer function
from `(R2dbcSession, Envelope)` to @scala[`Future[Done]`]@java[`CompletionStage<Done>`].

A handler that is consuming `ShoppingCart.Event` from `eventsBySlices` can look like this:

Scala
:  @@snip [R2dbcProjectionDocExample.scala](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala) { #handler }

Java
:  @@snip [R2dbcProjectionDocExample.java](/r2dbc/src/test/java/jdocs/home/projection/R2dbcProjectionDocExample.java) { #handler }

@@@ note { title=Hint }
Such simple handlers can also be defined as plain functions via the helper @scala[`R2dbcHandler.apply`]@java[`R2dbcHandler.fromFunction`] factory method.
@@@

### Grouped handler

When using @ref:[`R2dbcProjection.groupedWithin`](#groupedwithin) the handler is processing a @scala[`Seq`]@java[`List`] of envelopes.

Scala
:  @@snip [R2dbcProjectionDocExample.scala](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala) { #grouped-handler }

Java
:  @@snip [R2dbcProjectionDocExample.java](/r2dbc/src/test/java/jdocs/home/projection/R2dbcProjectionDocExample.java) { #grouped-handler }

### Stateful handler

The @apidoc[R2dbcHandler] can be stateful, with variables and mutable data structures. It is invoked by the `Projection` machinery
one envelope at a time and visibility guarantees between the invocations are handled automatically, i.e. no volatile
or other concurrency primitives are needed for managing the state as long as it's not accessed by other threads
than the one that called `process`.

@@@ note

It is important that the `Handler` instance is not shared between several `Projection` instances,
because then it would be invoked concurrently, which is not how it is intended to be used. Each `Projection`
instance should use a new `Handler` instance.

@@@

### Async handler

The @apidoc[Handler] can be used with `R2dbcProjection.atLeastOnceAsync` and
`R2dbcProjection.groupedWithinAsync` if the handler is not storing the projection result in the database.
The handler could send to a Kafka topic or integrate with something else.

There are several examples of such `Handler` in the @ref:[documentation for Cassandra Projections](cassandra.md#handler).
Same type of handlers can be used with `R2dbcProjection` instead of `CassandraProjection`.

### Actor handler

A good alternative for advanced state management is to implement the handler as an
@extref:[actor](pekko:typed/typed/actors.html) which is described in
@ref:[Processing with Actor](actor.md).

### Flow handler

An Apache Pekko Streams `FlowWithContext` can be used instead of a handler for processing the envelopes,
which is described in @ref:[Processing with Apache Pekko Streams](flow.md).

### Handler lifecycle

You can override the `start` and `stop` methods of the `R2dbcHandler` to implement initialization
before first envelope is processed and resource cleanup when the projection is stopped.
Those methods are also called when the `Projection` is restarted after failure.

See also @ref:[error handling](error.md).

### Using R2dbcSession outside a handler

An `R2dbcSession` can also be used outside of a projection handler, for example to query the projected data.
@apidoc[projection.r2dbc.*.R2dbcSession$] `withSession` runs the given function with a new transaction that is committed when the returned
@scala[`Future`]@java[`CompletionStage`] completes successfully, and rolled back if it fails. The connection factory
is the one configured by `pekko.projection.r2dbc.use-connection-factory`, unless another connection factory config path
is given.

Scala
:  @@snip [R2dbcProjectionDocExample.scala](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala) { #withSession }

Java
:  @@snip [R2dbcProjectionDocExample.java](/r2dbc/src/test/java/jdocs/home/projection/R2dbcProjectionDocExample.java) { #withSession }

## Offset types

The supported offset types of the `R2dbcProjection` are:

* @apidoc[pekko.persistence.query.TimestampOffset] that is used for @ref:[SourceProvider for eventsBySlices](eventsourced.md#sourceprovider-for-eventsbyslices) and @ref:[SourceProvider for changesBySlices](durable-state.md#sourceprovider-for-changesbyslices)
* other @apidoc[pekko.persistence.query.Offset] types
* @apidoc[MergeableOffset] that is used for @ref:[messages from Kafka](kafka.md#mergeable-offset)
* `String`
* `Int`
* `Long`
* Any other type that has a configured Pekko Serializer is stored with base64 encoding of the serialized bytes.

## Publish events for lower latency

See @extref:[eventsBySlices documentation](pekko-persistence-r2dbc:query.html#publish-events-for-lower-latency-of-eventsbyslices).


## Multiple plugins

Just like how multiple plugins can be configured as described for @extref[the R2DBC persistence plugin](pekko-persistence-r2dbc:config.html#multiple-plugins) multiple projection configurations are possible.

For Projection offset store you need another config section:

@@snip [conf](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala){#second-projection-config}

Note that the `use-connection-factory` property references the same connection settings as is used for the `second-r2dbc` plugins, but it could also
have been a separate connection pool configured as:

@@snip [conf](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala){#second-projection-config-with-connection-factory}

In that way you can use the default plugins for the write side and Projection `SourceProvider`, but use a separate database for the Projection
handlers and offset storage.

You start the Projections with the `ProjectionSettings` loaded from `"second-projection-r2dbc"`.

Scala
:  @@snip [Example.scala](/r2dbc/src/test/scala/docs/home/projection/R2dbcProjectionDocExample.scala){#projectionSettings}

Java
:  @@snip [Example.java](/r2dbc/src/test/java/jdocs/home/projection/R2dbcProjectionDocExample.java){#projectionSettings}
