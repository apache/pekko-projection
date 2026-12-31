/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.projection.grpc.producer

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

class EventProducerSettingsSpec
    extends ScalaTestWithActorTestKit("""
      pekko.projection.grpc.producer {
        query-plugin-id = "system-plugin"
        transformation-parallelism = 3
      }
      """)
    with AnyWordSpecLike {

  "The Java API of EventProducerSettings" should {

    "create settings from the configuration of the actor system" in {
      val settings = EventProducerSettings.create(system)
      settings.queryPluginId shouldBe "system-plugin"
      settings.transformationParallelism shouldBe 3
    }

    "create settings from the given configuration" in {
      val config = ConfigFactory
        .parseString("""
          query-plugin-id = "custom-plugin"
          transformation-parallelism = 5
          """)
        .withFallback(system.settings.config.getConfig("pekko.projection.grpc.producer"))
      val settings = EventProducerSettings.create(config)
      settings.queryPluginId shouldBe "custom-plugin"
      settings.transformationParallelism shouldBe 5
    }
  }
}
