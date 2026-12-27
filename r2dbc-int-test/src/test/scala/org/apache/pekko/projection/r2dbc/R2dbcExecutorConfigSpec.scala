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

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

import scala.concurrent.Promise
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.r2dbc.Dialect
import pekko.projection.ProjectionId
import pekko.projection.r2dbc.internal.R2dbcProjectionImpl
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import org.reactivestreams.Publisher
import org.scalatest.wordspec.AnyWordSpecLike
import reactor.core.publisher.Mono

/** Uses a stub connection, so this doesn't need a database. */
class R2dbcExecutorConfigSpec
    extends ScalaTestWithActorTestKit(TestConfig.config)
    with AnyWordSpecLike
    with LogCapturing {

  private val settings = R2dbcProjectionSettings(system)

  private def closeCallsExceeding(value: String): Config =
    ConfigFactory.parseString(s"${settings.useConnectionFactory}.close-calls-exceeding = $value")

  /** Runs a call that never completes and returns the probe that is notified when its connection is closed. */
  private def runStuckCall(config: Config) = {
    val closed = createTestProbe[String]()
    val handler: InvocationHandler = (_, method, _) =>
      method.getName match {
        case "beginTransaction" => Mono.empty[Void]()
        case "close"            => Mono.fromRunnable[Void](() => closed.ref ! "closed")
        case "toString"         => "StubConnection"
        case other              => throw new UnsupportedOperationException(other)
      }
    val connection = Proxy
      .newProxyInstance(getClass.getClassLoader, Array[Class[?]](classOf[Connection]), handler)
      .asInstanceOf[Connection]
    val connectionFactory = new ConnectionFactory {
      override def create(): Publisher[? <: Connection] = Mono.just(connection)
      override def getMetadata: ConnectionFactoryMetadata = () => "stub"
    }

    R2dbcProjectionImpl
      .createR2dbcExecutor(connectionFactory, settings, config)
      .withConnection("stuck call")(_ => Promise[Unit]().future)
    closed
  }

  "The R2dbcExecutor of a projection" must {

    "close the connection of a stuck call after the configured close-calls-exceeding" in {
      // much shorter than the default of 20 seconds
      runStuckCall(closeCallsExceeding("100 ms")).expectMessage(5.seconds, "closed")
    }

    "not close the connection of a stuck call when close-calls-exceeding is off" in {
      runStuckCall(closeCallsExceeding("off")).expectNoMessage(500.millis)
    }
  }
  "R2dbcOffsetStore.fromConfig" must {

    "fail for a dialect that has no offset store" in {
      val exception = intercept[IllegalArgumentException] {
        R2dbcProjectionImpl.createOffsetStore(
          ProjectionId("name", "key"),
          sourceProvider = None,
          settings.withDialect(Dialect.Oracle),
          r2dbcExecutor = null,
          databaseExecutionContext = system.executionContext)
      }
      exception.getMessage should include("[Oracle] is not supported")
    }
  }
}
