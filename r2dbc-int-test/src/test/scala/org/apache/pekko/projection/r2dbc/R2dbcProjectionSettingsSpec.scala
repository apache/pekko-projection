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

package org.apache.pekko.projection.r2dbc

import java.time.{ Duration => JDuration }

import scala.concurrent.duration._

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.typesafe.config.ConfigFactory

class R2dbcProjectionSettingsSpec extends AnyWordSpec with Matchers {

  private val settings =
    R2dbcProjectionSettings(ConfigFactory.load().getConfig(R2dbcProjectionSettings.DefaultConfigPath))

  "R2dbcProjectionSettings" should {

    "set the schema from a String" in {
      val withSchema = settings.withSchema("my_schema")
      withSchema shouldBe settings.withSchema(Some("my_schema"))
      withSchema.offsetTableWithSchema shouldBe s"my_schema.${settings.offsetTable}"
    }

    "not use a schema when it is blank" in {
      val withSchema = settings.withSchema("my_schema")
      withSchema.withSchema("").schema shouldBe None
      withSchema.withSchema(" ").schema shouldBe None
    }

    "set durations from Scala and Java types" in {
      settings.withTimeWindow(7.seconds).timeWindow shouldBe JDuration.ofSeconds(7)
      settings.withTimeWindow(JDuration.ofSeconds(7)).timeWindow shouldBe JDuration.ofSeconds(7)
      settings.withEvictInterval(8.seconds).evictInterval shouldBe JDuration.ofSeconds(8)
      settings.withEvictInterval(JDuration.ofSeconds(8)).evictInterval shouldBe JDuration.ofSeconds(8)
      settings.withDeleteInterval(9.seconds).deleteInterval shouldBe JDuration.ofSeconds(9)
      settings.withDeleteInterval(JDuration.ofSeconds(9)).deleteInterval shouldBe JDuration.ofSeconds(9)
      settings.withLogDbCallsExceeding(300.millis).logDbCallsExceeding shouldBe 300.millis
      settings.withLogDbCallsExceeding(JDuration.ofMillis(300)).logDbCallsExceeding shouldBe 300.millis
    }
  }
}
