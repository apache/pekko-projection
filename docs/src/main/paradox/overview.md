<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Overview

The purpose of Apache Pekko Projections is described in @ref:[Use Cases](use-cases.md).

In Pekko Projections you process a stream of events or records from a source to a projected model or external system.
Each event is associated with an offset representing the position in the stream. This offset is used for
resuming the stream from that position when the projection is restarted.

As the source you can select from:

* @ref:[Events from Apache Pekko Persistence](eventsourced.md)
* @ref:[State changes from Apache Pekko Persistence](durable-state.md)
* @ref:[Messages from Kafka](kafka.md)
* @ref:[Events from another service over gRPC](grpc.md)
* Building your own @apidoc[SourceProvider]

For the offset storage you can select from:

* @ref:[Offset in a relational DB with R2DBC](r2dbc.md)
* @ref:[Offset in Cassandra](cassandra.md)
* @ref:[Offset in a relational DB with JDBC](jdbc.md)
* @ref:[Offset in a relational DB with Slick](slick.md) (community-driven module, deprecated)

Those building blocks are assembled into a `Projection`. You can have many instances of it
@ref:[automatically distributed and run](running.md) in an Apache Pekko Cluster.

To see a complete example of an Apache Pekko Projections implementation review the @ref:[Getting Started Guide](getting-started/index.md).

## Comparing the sources

| Source | Provided by | Changing the number of projection instances |
|--------|-------------|---------------------------------------------|
| @ref:[`eventsByTag`](eventsourced.md#sourceprovider-for-eventsbytag) | Cassandra and JDBC journals | Limited by the number of tags, which is decided when the events are written |
| @ref:[`eventsBySlices`](eventsourced.md#sourceprovider-for-eventsbyslices) | R2DBC journal | Slice ranges can be changed later |
| @ref:[`changesByTag`](durable-state.md#sourceprovider-for-changesbytag) | JDBC durable state store | Limited by the number of tags, which is decided when the state is written |
| @ref:[`changesBySlices`](durable-state.md#sourceprovider-for-changesbyslices) | R2DBC durable state store | Slice ranges can be changed later |
| @ref:[Kafka](kafka.md) | Kafka topics | Limited by the number of topic partitions |
| @ref:[gRPC](grpc.md) | `eventsBySlices` of a producer in another service | Slice ranges can be changed later |

gRPC is a transport for events between services, not an offset storage. The consumer stores its offsets with the
@ref:[R2DBC module](r2dbc.md), which is currently the only supported offset storage for it.

## Comparing the offset storages

| | @ref:[R2DBC](r2dbc.md) | @ref:[JDBC](jdbc.md) | @ref:[Slick](slick.md) (deprecated) | @ref:[Cassandra](cassandra.md) |
|---|---|---|---|---|
| exactly-once | Yes | Yes | Yes | No |
| at-least-once | Yes | Yes | Yes | Yes |
| at-most-once | No | No | No | Yes |
| Handler can join the offset transaction | Yes, with `R2dbcSession` | Yes, with `JdbcSession` | Yes, with `DBIO` | No |
| Database access | Non-blocking, except H2 | Blocking, on a dedicated dispatcher | Blocking, on the Slick thread pool | Non-blocking |
| Detects duplicate and missing events | Yes, with slice queries | No | No | No |
| @ref:[Mergeable offsets](kafka.md#mergeable-offset), used for Kafka | Yes | Yes | Yes | No |
| Java API | Yes | Yes | No | Yes |
| Databases | PostgreSQL, YugabyteDB, MySQL, MariaDB, H2 | PostgreSQL, MySQL, SQL Server, Oracle, H2 (testing) | PostgreSQL, MySQL, SQL Server, Oracle, H2 (testing) | Cassandra |

exactly-once applies to changes that the handler makes in the same database transaction as the offset. A handler that
updates another system should be idempotent, whichever offset storage is used.

As a starting point:

* Use R2DBC for a new application with a relational database that it supports. Together with the R2DBC journal the number
  of projection instances can be changed later.
* Use JDBC when the database or the libraries used by the handler require it, for example for Oracle or SQL Server.
* Use Cassandra when the application already uses it and exactly-once is not needed.
* Use gRPC to consume events from another service without a message broker in between. Each consumer queries the journal of
  the producer, see @ref:[Scalability limitations](grpc.md#scalability-limitations).

## Dependencies

Apache Pekko Projections consists of several modules for specific technologies. The dependency section for
each module describes which dependency you should define in your project.

* @ref:[Events from Apache Pekko Persistence](eventsourced.md)
* @ref:[State changes from Apache Pekko Persistence](durable-state.md)
* @ref:[Messages from Kafka](kafka.md)
* @ref:[Events from another service over gRPC](grpc.md)
* @ref:[Offset in a relational DB with R2DBC](r2dbc.md)
* @ref:[Offset in Cassandra](cassandra.md)
* @ref:[Offset in a relational DB with JDBC](jdbc.md)
* @ref:[Offset in a relational DB with Slick](slick.md) (community-driven module, deprecated)

All of them share a dependency to `pekko-projection-core`:

@@dependency [sbt,Maven,Gradle] {
  group=org.apache.pekko
  artifact=pekko-projection-core_$scala.binary.version$
  version=$project.version$
}

@@project-info{ projectId="core" }

### Pekko version

Apache Pekko Projections requires **Pekko $pekko.version$** or later. See @extref:[Apache Pekko's Binary Compatibility Rules](pekko:common/binary-compatibility-rules.html) for details.

It is recommended to use the latest patch version of Apache Pekko.
It is important all Pekko dependencies are in the same version, so it is recommended to depend on
them explicitly to avoid problems with transient dependencies causing an unlucky mix of versions. For example:

@@dependency[sbt,Gradle,Maven] {
  symbol=PekkoVersion
  value=$pekko.version$
  group=org.apache.pekko
  artifact=pekko-cluster-sharding-typed_$scala.binary.version$
  version=PekkoVersion
  group2=org.apache.pekko
  artifact2=pekko-persistence-query_$scala.binary.version$
  version2=PekkoVersion
  group3=org.apache.pekko
  artifact3=pekko-discovery_$scala.binary.version$
  version3=PekkoVersion
}

### Transitive dependencies

The table below shows `pekko-projection-core`'s direct dependencies and the second tab shows all libraries it depends on transitively.

@@dependencies{ projectId="core" }

See the individual modules for their transitive dependencies.

### Pekko Classic

Apache Pekko Projections can be used with the @extref:[new Actor API](pekko:typed/actors.html) or
the @extref:[classic Actor API](pekko:index-classic.html). The documentation samples
show the new Actor API, and the @ref:[Apache Pekko Classic page](classic.md) highlights how to use it with the classic
Actor API.

## Contributing

Please feel free to contribute to Pekko and Pekko Projections by reporting issues you identify, or by suggesting changes to the code. Please refer to our [contributing instructions](https://github.com/apache/pekko/blob/main/CONTRIBUTING.md) to learn how it can be done.

We want Pekko to strive in a welcoming and open atmosphere and expect all contributors to respect our [code of conduct](https://www.apache.org/foundation/policies/conduct.html).
