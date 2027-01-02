<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Pekko Projection gRPC with producer push

Normally for @ref:[Pekko Projection gRPC](grpc.md) the consumer connects to the producers and requests them to stream
relevant journal events back.

In some use cases it is not possible for the consumer to connect to the producers, for example because of firewalls or
NAT in front of each producer. The consumer may also not know about all producers up front.
Pekko Projection gRPC producer push solves this by letting the producers initiate the connection to the consumer and
then push events that the consumer is interested in.

@@@ warning

This module is currently marked as @extref:[May Change](pekko:common/may-change.html)
in the sense that the API might be changed based on feedback from initial usage.
However, the module is ready for usage in production and we will not break serialization format of
messages or stored data.

@@@

## Overview

1. Entities store events in the journal of the producer.
1. The consumer service accepts gRPC connections from producers.
1. The producer establishes a replication stream to the consumer.
1. Events are read from the journal of the producer.
1. Event is emitted to the replication stream.
1. The consumer writes the incoming event directly to its configured journal, and then acknowledges it.
1. The producer stores its offset for the stream when the event has been acknowledged.
1. On the consumer, separate projections can run over the local journal with events from all producers.

A producer can push events for many entities, but the events of one entity must only be pushed by one producer.

## Dependencies

Producer push is provided by the Pekko Projection gRPC module, refer to
@ref:[the dependency info in the Pekko Projection gRPC page](grpc.md#dependencies).

## Consumer set up

Setting up the consumer starts with creating an @apidoc[EventProducerPushDestination] defining what stream id it will
accept. The stream id is a public identifier of entity types between producers and consumers, a producer pushing events
for unknown stream ids will be denied.

The destination is then passed to `grpcServiceHandler` of @apidoc[EventProducerPushDestination$] to get a gRPC service
handler that can be bound as a Pekko HTTP/gRPC endpoint:

Scala
:  @@snip [EventProducerPushSample.scala](/grpc-test/src/test/scala/org/apache/pekko/projection/grpc/producer/scaladsl/EventProducerPushSample.scala) { #consumerSetup }

Java
:  @@snip [EventProducerPushDestinationCompileTest.java](/grpc-test/src/test/java/org/apache/pekko/projection/grpc/consumer/javadsl/EventProducerPushDestinationCompileTest.java) { #consumerSetup }

The Protobuf descriptor parameter needs to contain descriptors for all Protobuf messages that the producer will publish,
unless not using Protobuf as wire format, in that case an empty list can be passed to the `EventProducerPushDestination`.
For more details about using Protobuf as wire format see [Serialization](#serialization).

Events are stored in the default journal, or the journal defined with `withJournalPluginId`. They keep the persistence
id and sequence number that they had in the producer, so the journal must not also have entities of its own with the same
persistence ids.

When there is no transformation in the consumer, the events are passed to the journal as they were serialized by the
producer, without deserializing and serializing them again. This is supported by the R2DBC, JDBC, Cassandra and
DynamoDB journals of Pekko, from version 2.0.0. An event that can't be deserialized is then not detected until it is read
from the journal, and event adapters for the write side of the journal are not used for these events.

Other journals, such as the in-memory journals for testing, may return the `SerializedEvent` wrapper instead of the
event. If you use such a journal, or need the event adapters, register a transformation that keeps the event, and then
the events are deserialized:

Scala
:  @@snip [EventProducerPushSample.scala](/grpc-test/src/test/scala/org/apache/pekko/projection/grpc/producer/scaladsl/EventProducerPushSample.scala) { #deserializeEvents }

Java
:  @@snip [EventProducerPushDestinationCompileTest.java](/grpc-test/src/test/java/org/apache/pekko/projection/grpc/consumer/javadsl/EventProducerPushDestinationCompileTest.java) { #deserializeEvents }

### Consumer defined filters

The consumer can define filters for what events it wants the producers to send. Filtered events will still have an entry
in the consumer journal but without any payload sent from the producer or stored in the consumer. Projections on the
consumer side keep track of the sequence number and offset of these entries, but don't pass them to the handler.

Scala
:  @@snip [EventProducerPushSample.scala](/grpc-test/src/test/scala/org/apache/pekko/projection/grpc/producer/scaladsl/EventProducerPushSample.scala) { #consumerFilters }

Java
:  @@snip [EventProducerPushDestinationCompileTest.java](/grpc-test/src/test/java/org/apache/pekko/projection/grpc/consumer/javadsl/EventProducerPushDestinationCompileTest.java) { #consumerFilters }

For a full overview of the available types of filters see
@ref:[the filter section of the Pekko Projection gRPC page](grpc.md#filters).

Note that there are some differences for producer push:

* The filters can't be changed after the destination has been started.
* Earlier events are not replayed, the sequence number in the `IncludeEntityIds` filter is not used.

### Transformation

The events and some of their metadata can be transformed before being stored in the consumer. `withTransformation` defines
a single transformation to use for all producers, while `withTransformationForOrigin` is invoked with an origin id
for the producer and additional metadata specified when setting up the producer, and can provide transformations based
on those.

Events are passed through as is when there is no transformation registered for them.

The payload transformation also allows for arbitrary filtering logic, returning a @scala[`None`]@java[`Optional.empty()`]
marks the event as filtered and avoids storing the payload in the consumer journal.

Scala
:  @@snip [EventProducerPushSample.scala](/grpc-test/src/test/scala/org/apache/pekko/projection/grpc/producer/scaladsl/EventProducerPushSample.scala) { #consumerTransformation }

Java
:  @@snip [EventProducerPushDestinationCompileTest.java](/grpc-test/src/test/java/org/apache/pekko/projection/grpc/consumer/javadsl/EventProducerPushDestinationCompileTest.java) { #consumerTransformation }

The persistence id transformation is also applied to filtered events, which don't have a payload. It must always map a
persistence id to the same new persistence id, so it should not depend on the event.

### Intercepting connections

Connections from producers can be intercepted by adding an interceptor. This can be used together with the
[additional connection metadata](#additional-connection-metadata) to add authentication, as an alternative to or in
addition to mTLS.

Scala
:  @@snip [EventProducerPushSample.scala](/grpc-test/src/test/scala/org/apache/pekko/projection/grpc/producer/scaladsl/EventProducerPushSample.scala) { #consumerInterceptor }

Java
:  @@snip [EventProducerPushDestinationCompileTest.java](/grpc-test/src/test/java/org/apache/pekko/projection/grpc/consumer/javadsl/EventProducerPushDestinationCompileTest.java) { #consumerInterceptor }

## Producer set up

The producer is essentially a special projection handler for a projection running on the producer. It could be a single
actor system running one projection handling all slices, or it could be
@extref:[Sharded Daemon Process](pekko:typed/cluster-sharded-daemon-process.html) pushing events for partitioned slices
of the entities.

The producer is created through @apidoc[EventProducerPush$], and its `handler` method returns a handler to be plugged
into an `atLeastOnceFlow` projection. The first parameter, the `originId`, is how the producer identifies itself to
the consumer.

Scala
:  @@snip [EventProducerPushSample.scala](/grpc-test/src/test/scala/org/apache/pekko/projection/grpc/producer/scaladsl/EventProducerPushSample.scala) { #producerSetup }

Java
:  @@snip [EventProducerPushCompileTest.java](/grpc-test/src/test/java/org/apache/pekko/projection/grpc/producer/javadsl/EventProducerPushCompileTest.java) { #producerSetup }

The projection is restarted when the connection is lost or an event could not be stored by the consumer. It then
continues from the stored offset, which means that events may be sent again. The consumer ignores events that it has
already stored.

Starting from snapshots is not supported by producer push. The `handler` method fails for an `EventProducerSource`
that is defined with `withStartingFromSnapshots`.

Replicated Event Sourcing uses producer push for
@ref:[edge replication](grpc-replicated-event-sourcing-transport.md#edge-replication), which is started with
`Replication.grpcEdgeReplication`. Don't push the `EventProducerSource` of a replicated entity yourself.

The R2DBC projection logs a warning when filtered events are passed to a flow handler. Producer push handles filtered
events so the warnings can be disabled with `pekko.projection.r2dbc.warn-about-filtered-events-in-flow = false`.

### Producer defined filters

The producer can also define filters, the payload of an event filtered by the producer is never passed over to the
consumer, regardless of configured consumer filters. The filters are defined using `withProducerFilter` on the
`EventProducerSource`.

### Additional connection metadata

It is possible to define additional connection metadata that is passed to the consumer on connection when constructing
the `EventProducerPush`. This can be used for authenticating a producer in the consumer interceptor, or providing
additional details to use when transforming events in the consumer.

## Serialization

If just passed the internal event instances of an application the producer will use Pekko Serialization to serialize each
event for pushing them to the consumer. This is convenient but tightly couples the producer and consumer so that they
must be upgraded in lock step, even though they are two separate systems.

To avoid problems and keep the lifecycles of the producer and consumer systems separate it is better to use an explicit
Protobuf message protocol for the events pushed. With Protobuf it is possible to evolve the messages without breaking
compatibility (the ability for the consumer to read the messages produced with older and newer versions of the producer).
Note that even with Protobuf it will still require care to not change the published events in incompatible ways.

In the producer this is done by transforming each type of event to an outgoing Protobuf message with the
`Transformation` passed to the `EventProducerSource` on construction.

On the consuming side it might be ok to store and use the Protobuf messages as they are, but it is also possible to
transform them from the wire protocol messages back to some application domain specific representation before storing
them in the journal, with `withTransformation` or `withTransformationForOrigin`.

## Configuration

The settings are in `pekko.projection.grpc.consumer.push-destination` and `pekko.projection.grpc.producer` of the
@ref:[reference configuration of the Pekko Projection gRPC page](grpc.md#reference-configuration).
