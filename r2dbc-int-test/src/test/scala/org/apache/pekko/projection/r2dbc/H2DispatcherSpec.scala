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

import java.sql.Connection
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.Future
import scala.jdk.CollectionConverters._
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.query.TimestampOffset
import pekko.persistence.r2dbc.Dialect
import pekko.projection.BySlicesSourceProvider
import pekko.projection.Projection
import pekko.projection.ProjectionId
import pekko.projection.r2dbc.R2dbcTimestampOffsetStoreSpec.TestTimestampSourceProvider
import pekko.projection.r2dbc.internal.OffsetPidSeqNr
import pekko.projection.r2dbc.internal.R2dbcOffsetStore
import pekko.projection.r2dbc.internal.R2dbcProjectionImpl
import pekko.projection.r2dbc.javadsl
import pekko.projection.r2dbc.scaladsl.R2dbcHandler
import pekko.projection.r2dbc.scaladsl.R2dbcProjection
import pekko.projection.r2dbc.scaladsl.R2dbcSession
import pekko.projection.testkit.scaladsl.ProjectionTestKit
import pekko.projection.testkit.scaladsl.TestSourceProvider
import pekko.stream.scaladsl.Source
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.h2.api.Trigger
import org.scalatest.BeforeAndAfterEach
import org.scalatest.wordspec.AnyWordSpecLike

object H2DispatcherSpec {

  private val H2ConnectionFactory = "h2-dispatcher-spec.connection-factory"
  private val PostgresConnectionFactory = "h2-dispatcher-spec.postgres-connection-factory"

  // The projections are configured for Postgres and H2 is used by a separate connection factory, independent of the
  // dialect of the other tests. Nothing connects to Postgres.
  val config: Config = ConfigFactory
    .parseString(s"""
      pekko.projection.r2dbc.dialect = "postgres"
      pekko.projection.r2dbc.use-connection-factory = "$PostgresConnectionFactory"

      h2-dispatcher-spec.dispatcher {
        type = Dispatcher
        executor = "thread-pool-executor"
        thread-pool-executor.fixed-pool-size = 4
      }
      $H2ConnectionFactory = $${pekko.persistence.r2dbc.connection-factory}
      $H2ConnectionFactory {
        driver = "h2"
        h2.database = "h2-dispatcher-spec-${UUID.randomUUID()}"
        h2.use-dispatcher = "h2-dispatcher-spec.dispatcher"
      }
      $PostgresConnectionFactory = $${pekko.persistence.r2dbc.connection-factory}
      $PostgresConnectionFactory {
        driver = "postgres"
        h2.use-dispatcher = "h2-dispatcher-spec.dispatcher"
      }
      """)
    .withFallback(ConfigFactory.load())
    .resolve()

  final case class Executed(table: String, thread: String)

  private val executed = new ConcurrentLinkedQueue[Executed]

  /** Called by H2 for each statement, in the thread that executes the statement. */
  class RecordThread extends Trigger {
    private var table = ""

    override def init(
        conn: Connection,
        schemaName: String,
        triggerName: String,
        tableName: String,
        before: Boolean,
        triggerType: Int): Unit =
      table = tableName.toLowerCase

    override def fire(conn: Connection, oldRow: Array[AnyRef], newRow: Array[AnyRef]): Unit =
      executed.add(Executed(table, Thread.currentThread().getName))
  }
}

class H2DispatcherSpec
    extends ScalaTestWithActorTestKit(H2DispatcherSpec.config)
    with AnyWordSpecLike
    with BeforeAndAfterEach
    with LogCapturing {
  import H2DispatcherSpec._

  private val table = "h2_dispatcher_spec"
  private val insertSql = s"INSERT INTO $table (id) VALUES (1)"

  private val settings = R2dbcProjectionSettings(system)
    .withDialect(Dialect.H2)
    .withUseConnectionFactory(H2ConnectionFactory)
    .withOffsetBatchSize(2)

  private val offsetTable = settings.offsetTable
  private val timestampOffsetTable = settings.timestampOffsetTable

  private val r2dbcExecutor =
    R2dbcProjectionImpl.createR2dbcExecutor(
      R2dbcProjectionImpl.connectionFactory(settings, ConfigFactory.empty()),
      settings,
      ConfigFactory.empty())

  private val projectionTestKit = ProjectionTestKit(system)

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    r2dbcExecutor
      .executeDdls("create table and triggers") { connection =>
        val triggers = Vector(table, offsetTable, timestampOffsetTable).map { t =>
          s"CREATE TRIGGER record_thread_$t BEFORE INSERT, UPDATE, DELETE ON $t " +
          s"FOR EACH STATEMENT CALL '${classOf[RecordThread].getName}'"
        }
        (s"CREATE TABLE $table (id INT NOT NULL)" +: triggers).map(connection.createStatement)
      }
      .futureValue
  }

  override protected def beforeEach(): Unit = {
    super.beforeEach()
    executed.clear()
  }

  private def createOffsetStore(sourceProvider: Option[BySlicesSourceProvider] = None): R2dbcOffsetStore =
    R2dbcProjectionImpl.createOffsetStore(
      genProjectionId(),
      sourceProvider,
      settings,
      r2dbcExecutor,
      R2dbcProjectionImpl.databaseExecutionContext(settings, ConfigFactory.empty()))

  private def genProjectionId() = ProjectionId(UUID.randomUUID().toString, "00")

  private def executedShouldBeOnH2Dispatcher(tables: String*): Unit = {
    val statements = executed.asScala.toVector
    statements.map(_.table) shouldBe tables.toVector
    statements.filterNot(_.thread.contains("h2-dispatcher-spec.dispatcher")) shouldBe empty
  }

  private class TwoStatementsHandler[Envelope] extends R2dbcHandler[Envelope] {
    override def process(session: R2dbcSession, envelope: Envelope): Future[Done] =
      session
        .updateOne(session.createStatement(insertSql))
        .flatMap(_ => session.updateOne(session.createStatement(insertSql)))(session.ec)
        .map(_ => Done)(session.ec)
  }

  private def sourceProvider = TestSourceProvider[Long, Long](Source.single(1L), identity)

  private def runUntilExecuted(projection: Projection[?], numberOfStatements: Int): Unit =
    projectionTestKit.run(projection) {
      executed.size shouldBe numberOfStatements
    }

  "The database execution context" must {

    "be selected by the driver of the connection factory" in {
      def threadName(s: R2dbcProjectionSettings): String =
        Future(Thread.currentThread().getName)(
          R2dbcProjectionImpl.databaseExecutionContext(s, ConfigFactory.empty())).futureValue

      val defaultSettings = R2dbcProjectionSettings(system)
      defaultSettings.dialect shouldBe Dialect.Postgres
      threadName(defaultSettings.withUseConnectionFactory(H2ConnectionFactory)) should include(
        "h2-dispatcher-spec.dispatcher")

      val h2Settings = defaultSettings.withDialect(Dialect.H2)
      (threadName(h2Settings.withUseConnectionFactory(PostgresConnectionFactory)) should not).include(
        "h2-dispatcher-spec.dispatcher")
    }
  }

  "R2dbcSession.withSession of a H2 connection factory" must {

    "run all statements on the H2 dispatcher, also when the projections use another dialect" in {
      R2dbcSession
        .withSession(system, H2ConnectionFactory) { session =>
          session.update(Vector.fill(2)(session.createStatement(insertSql)))
        }
        .futureValue
      executedShouldBeOnH2Dispatcher(table, table)
    }

    "run a statement in a callback on the ec of the session on the H2 dispatcher" in {
      R2dbcSession
        .withSession(system, H2ConnectionFactory) { session =>
          new TwoStatementsHandler[Long].process(session, 1L)
        }
        .futureValue
      executedShouldBeOnH2Dispatcher(table, table)
    }

    "run all statements on the H2 dispatcher with the javadsl" in {
      javadsl.R2dbcSession
        .withSession(
          system,
          H2ConnectionFactory,
          (session: javadsl.R2dbcSession) =>
            session.update(Vector.fill(2)(session.createStatement(insertSql)).asJava))
        .asScala
        .futureValue
      executedShouldBeOnH2Dispatcher(table, table)
    }
  }

  "A projection with H2" must {

    "run the handler and store the offset on the H2 dispatcher with exactlyOnce" in {
      val projection = R2dbcProjection.exactlyOnce(
        genProjectionId(),
        Some(settings),
        sourceProvider,
        () => new TwoStatementsHandler[Long])
      runUntilExecuted(projection, 3)
      executedShouldBeOnH2Dispatcher(table, table, offsetTable)
    }

    "run the handler and store the offset on the H2 dispatcher with groupedWithin" in {
      val projection = R2dbcProjection.groupedWithin(
        genProjectionId(),
        Some(settings),
        sourceProvider,
        () => new TwoStatementsHandler[Seq[Long]])
      runUntilExecuted(projection, 3)
      executedShouldBeOnH2Dispatcher(table, table, offsetTable)
    }

    "run the handler and store the offset on the H2 dispatcher with atLeastOnce" in {
      val projection = R2dbcProjection
        .atLeastOnce(genProjectionId(), Some(settings), sourceProvider, () => new TwoStatementsHandler[Long])
        .withSaveOffset(1, settings.logDbCallsExceeding)
      runUntilExecuted(projection, 3)
      executedShouldBeOnH2Dispatcher(table, table, offsetTable)
    }
  }

  "The H2 offset store" must {

    "save a primitive offset on the H2 dispatcher" in {
      createOffsetStore().saveOffset(OffsetPidSeqNr(1L)).futureValue
      executedShouldBeOnH2Dispatcher(offsetTable)
    }

    "save batches of timestamp offsets on the H2 dispatcher" in {
      val clock = TestClock.nowMicros()
      val offsetStore = createOffsetStore(Some(new TestTimestampSourceProvider(0, 1023, clock)))
      // two multi-row inserts and one insert for the remaining one
      val offsets = (1 to 5).map { n =>
        OffsetPidSeqNr(TimestampOffset(clock.instant(), Map(s"p$n" -> 1L)), s"p$n", 1L)
      }
      offsetStore.saveOffsets(offsets).futureValue
      executedShouldBeOnH2Dispatcher(timestampOffsetTable, timestampOffsetTable, timestampOffsetTable)
    }

    "set the offset on the H2 dispatcher" in {
      val clock = TestClock.nowMicros()
      val offsetStore = createOffsetStore(Some(new TestTimestampSourceProvider(0, 1023, clock)))
      offsetStore.saveOffset(OffsetPidSeqNr(TimestampOffset(clock.instant(), Map("p1" -> 1L)), "p1", 1L)).futureValue
      executed.clear()

      // delete of newer offsets followed by insert
      offsetStore.managementSetOffset(TimestampOffset(clock.instant(), Map("p1" -> 1L))).futureValue
      executedShouldBeOnH2Dispatcher(timestampOffsetTable, timestampOffsetTable)
    }
  }
}
