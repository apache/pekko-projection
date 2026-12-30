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

package org.apache.pekko.projection.grpc.consumer

import org.apache.pekko
import pekko.grpc.scaladsl.MetadataBuilder
import pekko.grpc.scaladsl.StringEntry

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

class GrpcQuerySettingsSpec extends AnyWordSpecLike with Matchers {
  "The GrpcQuerySettings" should {
    "parse from config" in {
      val config = ConfigFactory.parseString(""" 
        stream-id = "my-stream-id"
        additional-request-headers {
          "x-auth-header" = "secret"
        }
      """)

      val settings = GrpcQuerySettings(config)
      settings.streamId shouldBe "my-stream-id"
      settings.additionalRequestMetadata.map(_.asList) shouldBe Some(List("x-auth-header" -> StringEntry("secret")))
      settings.initialConsumerFilter shouldBe empty
    }

    "keep the initial consumer filter and the request metadata when either is changed" in {
      val metadata = new MetadataBuilder().addText("x-auth-header", "secret").build()
      val excludeTags = ConsumerFilter.ExcludeTags(Set("a"))

      val filterLast = GrpcQuerySettings("my-stream-id")
        .withAdditionalRequestMetadata(metadata)
        .withInitialConsumerFilter(Vector(excludeTags))
      // Java API, with a list of a subtype of FilterCriteria
      val filterFirst = GrpcQuerySettings
        .create("my-stream-id")
        .withInitialConsumerFilter(java.util.List.of[ConsumerFilter.ExcludeTags](excludeTags))
        .withAdditionalRequestMetadata(metadata)

      Seq(filterLast, filterFirst).foreach { settings =>
        settings.streamId shouldBe "my-stream-id"
        settings.additionalRequestMetadata shouldBe Some(metadata)
        settings.initialConsumerFilter shouldBe Vector(excludeTags)
      }
    }
  }

}
