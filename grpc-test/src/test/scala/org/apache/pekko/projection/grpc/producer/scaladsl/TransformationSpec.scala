/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.producer.scaladsl

import org.apache.pekko
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.grpc.producer.scaladsl.EventProducer.Transformation
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.Future

class TransformationSpec extends AnyWordSpec with Matchers with ScalaFutures {

  def envelope(payload: String, meta: Option[Any] = None) =
    new EventEnvelope[String](
      offset = null,
      persistenceId = "pid1",
      sequenceNr = 1,
      Some(payload),
      timestamp = System.currentTimeMillis(),
      entityType = "banana",
      slice = 5,
      eventMetadata = meta,
      filtered = false,
      source = "").asInstanceOf[EventEnvelope[Any]]

  "The gRPC event Transformation" should {

    "transform simple" in {
      val transformer = Transformation.empty.registerMapper((_: String) => Some("mapped"))
      transformer(envelope("whatever")).futureValue should ===(Some("mapped"))
    }

    "transform filter out simple" in {
      val transformer = Transformation.empty.registerMapper((_: String) => None)
      transformer(envelope("whatever")).futureValue should ===(None)
    }

    "transform simple async" in {
      val transformer = Transformation.empty.registerAsyncMapper((_: String) => Future.successful(Some("mapped")))
      transformer(envelope("whatever")).futureValue should ===(Some("mapped"))
    }

    "transform low level with metadata" in {
      val transformer =
        Transformation.empty.registerAsyncEnvelopeMapper((env: EventEnvelope[String]) =>
          Future.successful(env.eventMetadata))
      transformer(envelope("whatever", Some("meta"))).futureValue should ===(Some("meta"))
    }

    "explain how to fix a missing event transformation" in {
      val failure = Transformation.empty(envelope("whatever", Some("meta"))).failed.futureValue
      failure shouldBe a[IllegalArgumentException]
      failure.getMessage should include("java.lang.String")
      failure.getMessage should include("Register a mapper or use Transformation.identity")
    }

    "fallback if no transformer exist for event" in {
      val transformer = Transformation.empty.registerOrElseMapper(_ => Some("fallback"))
      transformer(envelope("whatever", Some("meta"))).futureValue should ===(Some("fallback"))
    }

    "fallback low level with metadata if no transformer exist for event" in {
      val transformer = Transformation.empty.registerAsyncEnvelopeOrElseMapper((env: EventEnvelope[Any]) =>
        Future.successful(env.eventMetadata))
      transformer(envelope("whatever", Some("meta"))).futureValue should ===(Some("meta"))
    }
  }

}
