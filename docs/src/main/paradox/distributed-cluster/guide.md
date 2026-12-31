<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Guide

As a hands-on guide we will step by step implement a distributed shopping cart, where a user can add and
remove items and finally check the selected goods out.

A shopping cart is a somewhat synthetic example, but, it is a domain we expect
you will quickly understand, so that we can focus on explaining the various features of Pekko Distributed Cluster.

The samples require Java 17 or later and use Scala 2.13. They use a version of Pekko Projection that has the gRPC module,
which is new in 2.0.0. To run them with another version, for example a @ref:[snapshot](../snapshots.md), set the system property
`pekko-projection.version`, both with sbt and Maven.

To keep things simple, the samples only support PostgreSQL. You should be able to adjust the SQL scripts in `ddl-scripts` to
suit your own preferred database, if it is supported by the @ref:[R2DBC module](../r2dbc.md). You also have to change the R2DBC
driver dependency, and the `dialect` and `connection-factory` settings of `pekko.persistence.r2dbc` in `persistence.conf`.

@@toc { depth=2 }

@@@ index

1. [Event Sourced Shopping Cart](guide/1-event-sourced-shopping-cart.md)
2. [Service to Service](guide/2-service-to-service.md)
3. [Active Active](guide/3-active-active.md)
4. [Deploying the service](guide/4-deploying.md)

@@@
