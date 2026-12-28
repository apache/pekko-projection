<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements. See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License. You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->

# Migration Guides

## Migration from 1.x to 2.0

Apache Pekko Projection 2.0 is not binary compatible with the 1.x releases. All Apache Pekko modules that you use
need to be upgraded to their 2.x releases together.

### Java and Scala versions

* Java 17 is the minimum version.
* Scala 2.12 is no longer supported. Use Scala 2.13 or Scala 3.

### Apache Pekko 2.x

Apache Pekko Projection 2.0.0 requires Apache Pekko 2.1.0 or later. Read the
@extref:[Apache Pekko 1.x to 2.x migration guide](pekko:migration/migration-guide-1.x-2.x.html) first, since most of
the source changes that you need are described there.

Use the 2.x releases of the other Apache Pekko modules that the projection modules depend on:

| Projection module | Requires |
|---|---|
| pekko-projection-kafka | Apache Pekko Connectors Kafka 2.0.0 |
| pekko-projection-r2dbc | Apache Pekko Persistence R2DBC 2.0.0 |
| pekko-projection-grpc | Apache Pekko gRPC 2.0.0 and Apache Pekko HTTP 2.0.1 |

If you read the events from Apache Pekko Persistence JDBC or Apache Pekko Persistence Cassandra, use their 2.0.0
releases.

### Removed deprecated methods

Methods that were deprecated in the 1.x releases have been removed.

| Removed | Replacement |
|---|---|
| `CassandraProjection.createOffsetTableIfNotExists` | `CassandraProjection.createTablesIfNotExists` |
| `JdbcProjection.createOffsetTableIfNotExists` | `JdbcProjection.createTablesIfNotExists` |
| `JdbcProjection.dropOffsetTableIfExists` | `JdbcProjection.dropTablesIfExists` |
| `SlickProjection.createOffsetTableIfNotExists` | `SlickProjection.createTablesIfNotExists` |
| `SlickProjection.dropOffsetTableIfExists` | `SlickProjection.dropTablesIfExists` |
| `JdbcHandler.fromFunction` (Java DSL) with a Scala function | `JdbcHandler.fromFunction` with a Java functional interface |

### Java API changes

The Java DSL has been reviewed. Code that passes lambdas or method references to these methods compiles without
changes, but it needs to be recompiled, since the changes are not binary compatible.

Scala types are no longer used in these Java DSL signatures:

| Method (Java DSL) | 1.x | 2.0 |
|---|---|---|
| `Handler.fromFunction` | takes a `scala.Function1` | takes a `java.util.function.Function` |
| `R2dbcSession.select` and `R2dbcSession.selectOne` | take a `scala.Function1` in a second parameter list | take a `java.util.function.Function` as the second parameter |
| `TestSourceProvider.withExtractCreationTimeFunction` | the function returns a Scala `Long`, which is `Object` in Java | the function returns a `java.lang.Long` |

Scala code that calls the Java DSL `R2dbcSession.select` or `R2dbcSession.selectOne` has to pass the row mapping
function as the second argument, `session.select(statement, mapRow)`, instead of in a second parameter list.

The type parameters of function, supplier and collection parameters have been widened with wildcards, for example
`Supplier<? extends Handler<Envelope>>` instead of `Supplier<Handler<Envelope>>`. A function, supplier or collection
that is declared with a subtype or a supertype is now accepted. This applies to:

* the handler suppliers of `CassandraProjection`, `JdbcProjection`, `R2dbcProjection` and `TestProjection`, and the
  session suppliers of `JdbcProjection`
* `Handler.fromFunction`, `JdbcHandler.fromFunction` and `R2dbcHandler.fromFunction`
* `TestSourceProvider` and `TestProjection.withOffsetStoreFactory`
* `R2dbcSession.withSession`, `R2dbcSession.update`, `R2dbcSession.select` and `R2dbcSession.selectOne`

Code that explicitly declares a variable with the old parameter type still compiles.

### pekko-projection-slick

Slick has been upgraded from 3.5.1 to 3.6.1. See the [Slick release notes](https://github.com/slick/slick/releases)
for changes that affect your own Slick code.

### pekko-projection-r2dbc

pekko-projection-r2dbc was part of Apache Pekko Persistence R2DBC in the 1.x releases and had the version of that
project. It is now released with Apache Pekko Projection:

* Use the same version for pekko-projection-r2dbc as for the other Apache Pekko Projection modules. It is included
  in the pekko-projection-bom.
* The packages, the configuration paths and the offset store tables have not changed.
* Read the migration guide of
  @extref:[Apache Pekko Persistence R2DBC](pekko-persistence-r2dbc:migration-guides.html) too. In particular, its
  MySQL time zone change also applies to the `projection_timestamp_offset_store` table.

Changes in behavior:

* When an envelope is skipped by the `skip` or `retryAndSkip` recovery strategy, its offset is now stored. Before,
  the offset of a skipped envelope could be left out, and the envelope could be delivered again after a restart.
* When the offsets that are found for a range of slices were stored with more than one projection key, the projection
  starts from the latest offset of the slice that is furthest behind, instead of from the latest offset overall. This
  happens after the number of projection instances has been changed, and can result in events being processed again.
* Old offsets are only deleted while the projection is running.

New settings in `pekko.projection.r2dbc`, see the @ref:[reference configuration](r2dbc.md#reference-configuration):

* `offset-store.offset-batch-size`, default `20`
* `warn-about-filtered-events-in-flow`, default `true`

### Migrating from Akka Projection

Apache Pekko Projection 2.0 includes pekko-projection-grpc, which corresponds to akka-projection-grpc. The
configuration paths start with `pekko.projection.grpc` instead of `akka.projection.grpc`, and the packages with
`org.apache.pekko.projection.grpc` instead of `akka.projection.grpc`. The wire protocol has its own Protobuf package,
so an Akka producer and an Apache Pekko consumer, or the other way around, can't be connected.

The Java DSL of pekko-projection-grpc differs from akka-projection-grpc in these signatures:

* `Transformation.registerOrElseMapper` and `Transformation.registerAsyncOrElseMapper` of the producer take a
  `java.util.function.Function` instead of a `scala.Function1`.
* `Replication.entityRefFactory` returns a `java.util.function.Function` instead of a `scala.Function1`.
* `Replica.getAdditionalQueryRequestMetadata` returns the `org.apache.pekko.grpc.javadsl.Metadata` instead of the
  `scaladsl` one.
* Function, predicate and collection parameters have been widened with wildcards, for example
  `Set<? extends Replica>` in `ReplicationSettings.create`.
