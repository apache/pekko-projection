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

# Release Notes (2.0.x)

Apache Pekko Projection 2.0.x releases support Java 17 and above.

## 2.0.0

@@@ warning

Apache Pekko Projection 2.0.0 is a new major release. It is not binary compatible with the 1.x releases and it
requires Apache Pekko 2.x. Please read the @ref:[Migration Guide](../migration-guides.md) before upgrading.

@@@

Release notes for Apache Pekko Projection 2.0.0. See [GitHub Milestone for 2.0.0](https://github.com/apache/pekko-projection/milestone/3?closed=1)
for a fuller list of changes. There was no 1.2.0 release, so these notes list the changes since 1.1.0.

### Main changes

* Apache Pekko 2.1.0 is the new minimum Pekko version ([PR674](https://github.com/apache/pekko-projection/pull/674), [PR758](https://github.com/apache/pekko-projection/pull/758))
* Java 17 is the new minimum version ([PR307](https://github.com/apache/pekko-projection/pull/307))
* Scala 2.12 support has been dropped. The release is published for Scala 2.13 and Scala 3 ([PR305](https://github.com/apache/pekko-projection/pull/305))
* Code that was deprecated in the 1.x releases has been removed, see the @ref:[Migration Guide](../migration-guides.md#removed-deprecated-methods) ([PR314](https://github.com/apache/pekko-projection/pull/314))
* The Java DSL no longer uses Scala function types in its method signatures, and accepts functions, suppliers and collections that are declared with a subtype or a supertype, see the @ref:[Migration Guide](../migration-guides.md#java-api-changes) ([PR778](https://github.com/apache/pekko-projection/pull/778))
* New pekko-projection-grpc module, see @ref:[gRPC](../grpc.md) ([PR457](https://github.com/apache/pekko-projection/pull/457), [PR478](https://github.com/apache/pekko-projection/pull/478))
* pekko-projection-r2dbc has been moved to this repository from [Apache Pekko Persistence R2DBC](https://github.com/apache/pekko-persistence-r2dbc), see @ref:[R2DBC](../r2dbc.md) ([PR479](https://github.com/apache/pekko-projection/pull/479))
* Brought up to date with Akka Projection 1.4.x, and with most of the 1.5.x changes, which have become available under the Apache License, version 2.0 ([PR476](https://github.com/apache/pekko-projection/pull/476), [PR484](https://github.com/apache/pekko-projection/pull/484), [PR504](https://github.com/apache/pekko-projection/pull/504), [PR505](https://github.com/apache/pekko-projection/pull/505)). The 1.5.x changes that have not been ported are tracked in [#766](https://github.com/apache/pekko-projection/issues/766).

### Additions

#### Projections over gRPC

All of this is new, as the module is new in this release.

* @ref:[Projections over gRPC](../grpc.md), for consuming the events of another service with a projection
* @ref:[Replicated Event Sourcing over gRPC](../grpc-replicated-event-sourcing-transport.md), including indirect replication through other replicas ([PR769](https://github.com/apache/pekko-projection/pull/769))
* @ref:[gRPC producer push](../grpc-producer-push.md), where the producer opens the connection to the consumer ([PR770](https://github.com/apache/pekko-projection/pull/770))
* Producer and consumer defined @ref:[filters](../grpc.md#filters), including:
    * topic filters on the producer ([PR725](https://github.com/apache/pekko-projection/pull/725)) and topic criteria in consumer filters ([PR730](https://github.com/apache/pekko-projection/pull/730))
    * an initial consumer filter in `GrpcQuerySettings` ([PR768](https://github.com/apache/pekko-projection/pull/768))
    * `ConsumerFilter.excludeAll` ([PR722](https://github.com/apache/pekko-projection/pull/722))
* Producer streams and replay can @ref:[start from snapshots](../grpc.md#starting-from-snapshots) ([PR729](https://github.com/apache/pekko-projection/pull/729))
* Synchronous envelope mapping for projections that consume over gRPC ([PR707](https://github.com/apache/pekko-projection/pull/707))
* More `GrpcReadJournal` factory methods ([PR659](https://github.com/apache/pekko-projection/pull/659))
* Better support for Protobuf `Message` events ([PR507](https://github.com/apache/pekko-projection/pull/507))

#### pekko-projection-eventsourced and pekko-projection-durable-state

* Source providers for `eventsBySlices` that use snapshots as starting points, see @ref:[Event Sourced](../eventsourced.md) ([PR724](https://github.com/apache/pekko-projection/pull/724))
* An initial offset can be given for an `eventsBySlices` query ([PR709](https://github.com/apache/pekko-projection/pull/709))
* Source provider factory methods that take a query plugin instance ([PR454](https://github.com/apache/pekko-projection/pull/454))
* `sliceForPersistenceId` and `sliceRanges` of `EventSourcedProvider` support persistence plugins that are configured at runtime ([PR302](https://github.com/apache/pekko-projection/pull/302))
* `CanTriggerReplay`, so that a projection can ask the source to replay events that it has missed ([PR476](https://github.com/apache/pekko-projection/pull/476))

#### pekko-projection-r2dbc

These are changes since the pekko-projection-r2dbc 1.x releases, which were part of Apache Pekko Persistence R2DBC.

* MySQL support ([PR495](https://github.com/apache/pekko-projection/pull/495))
* MariaDB support ([PR671](https://github.com/apache/pekko-projection/pull/671))
* H2 support, with the offset store tables created automatically ([PR668](https://github.com/apache/pekko-projection/pull/668))
* `R2dbcSession.withSession`, for using a session outside a handler ([PR664](https://github.com/apache/pekko-projection/pull/664))
* When the projection key changes, for example when scaling down the number of projection instances, the projection starts from the earliest slice instead of the latest offset ([PR665](https://github.com/apache/pekko-projection/pull/665))

#### pekko-projection-jdbc

* Opt-in `table-specific-index` setting for PostgreSQL and H2, to give each offset table its own secondary index name, see @ref:[Multiple offset tables in one schema](../jdbc.md#multiple-offset-tables-in-one-schema) ([PR708](https://github.com/apache/pekko-projection/pull/708))

#### Build

* Compatibility with Scala 3.8 and later ([PR523](https://github.com/apache/pekko-projection/pull/523), [PR529](https://github.com/apache/pekko-projection/pull/529))

### Bug Fixes

* pekko-projection-r2dbc:
    * Store the offset of envelopes that are skipped by the recovery strategy, in at-least-once ([PR763](https://github.com/apache/pekko-projection/pull/763)), exactly-once ([PR764](https://github.com/apache/pekko-projection/pull/764)) and grouped async ([PR737](https://github.com/apache/pekko-projection/pull/737)) projections
    * Only run the task that deletes old offsets while the projection is running ([PR620](https://github.com/apache/pekko-projection/pull/620))
    * Load the payload of durable state backtracking updates in the Java API ([PR739](https://github.com/apache/pekko-projection/pull/739))
* pekko-projection-jdbc:
    * Close the `Statement` and `ResultSet` in `JdbcSessionUtil.tryWithResource` ([PR618](https://github.com/apache/pekko-projection/pull/618))
    * Remove debug output when a projection is shut down ([PR736](https://github.com/apache/pekko-projection/pull/736))
* pekko-projection-slick: clearer error for unsupported JDBC profiles ([PR735](https://github.com/apache/pekko-projection/pull/735))
* pekko-projection-kafka: create the Kafka metadata client when the source is materialized, so that it is not leaked when the source is never run ([PR621](https://github.com/apache/pekko-projection/pull/621))
* pekko-projection-eventsourced and pekko-projection-durable-state: handle `DeletedDurableState` when extracting the creation time ([PR453](https://github.com/apache/pekko-projection/pull/453))
* pekko-projection-testkit: wait for the initial offset before starting a projection ([PR734](https://github.com/apache/pekko-projection/pull/734))

### Dependency Upgrades

* Apache Pekko 2.1.0
* Apache Pekko HTTP 2.0.1 and Apache Pekko gRPC 2.0.0 (pekko-projection-grpc)
* Apache Pekko Connectors Kafka 2.0.0 (pekko-projection-kafka)
* Apache Pekko Persistence R2DBC 2.0.0 (pekko-projection-r2dbc)
* Slick 3.6.1 (pekko-projection-slick) ([PR313](https://github.com/apache/pekko-projection/pull/313))
* Jackson 2.23.1
* protobuf-java 4.35.0 ([PR513](https://github.com/apache/pekko-projection/pull/513))
