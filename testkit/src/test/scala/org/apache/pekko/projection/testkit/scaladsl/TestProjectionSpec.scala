/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.testkit.scaladsl

import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration._
import scala.util.Try

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Behavior
import pekko.actor.typed.scaladsl.Behaviors
import pekko.projection.HandlerRecoveryStrategy
import pekko.projection.ProjectionId
import pekko.projection.StatusObserver
import pekko.projection.scaladsl.ActorHandler
import pekko.projection.scaladsl.Handler
import pekko.projection.testkit.internal.TestInMemoryOffsetStoreImpl
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.scaladsl.TestSink
import pekko.util.Timeout
import org.scalatest.wordspec.AnyWordSpecLike

object TestProjectionSpec {
  trait Command
  final case class Handle(envelope: Int, replyTo: ActorRef[Done]) extends Command

  def appender(strBuffer: StringBuffer): Behavior[Command] = Behaviors.receiveMessage {
    case Handle(i, replyTo) =>
      if (strBuffer.toString.isEmpty) strBuffer.append(i)
      else strBuffer.append("-").append(i)
      replyTo.tell(Done)
      appender(strBuffer)
  }

  class AppenderActorHandler(behavior: Behavior[Command])(implicit system: ActorSystem[?])
      extends ActorHandler[Int, Command](behavior) {
    import pekko.actor.typed.scaladsl.AskPattern._

    implicit val askTimeout: Timeout = 5.seconds

    override def process(actor: ActorRef[Command], envelope: Int): Future[Done] = {
      actor.ask[Done](replyTo => Handle(envelope, replyTo))
    }
  }
}

class TestProjectionSpec extends ScalaTestWithActorTestKit with LogCapturing with AnyWordSpecLike {
  import TestProjectionSpec._

  val projectionTestKit: ProjectionTestKit = ProjectionTestKit(system)
  val projectionId: ProjectionId = ProjectionId("name", "key")

  private class DeferredInitialOffsetStore(initialSave: Future[Done]) extends TestInMemoryOffsetStoreImpl[Int] {
    val initialWrite = Promise[Done]()

    override def saveOffset(id: ProjectionId, offset: Int): Future[Done] =
      if (offset == 3) {
        val written = initialSave.flatMap(_ => super.saveOffset(id, offset))(ExecutionContext.parasitic)
        initialWrite.completeWith(written)
        written
      } else super.saveOffset(id, offset)
  }

  private def finiteSource: TestSourceProvider[Int, Int] =
    TestSourceProvider(Source(List(1, 4)), (i: Int) => i)
      .withStartSourceFrom((last, current) => current <= last)
      .withAllowCompletion(true)

  "TestProjection" must {

    "run an ActorHandler" in {
      val strBuffer = new StringBuffer()
      val sp = TestSourceProvider(Source(1 to 6), (i: Int) => i)
      val prj = TestProjection(projectionId, sp, () => new AppenderActorHandler(appender(strBuffer)))

      // stop as soon we observe that all expected elements passed through
      projectionTestKit.run(prj) {
        strBuffer.toString shouldBe "1-2-3-4-5-6"
      }
    }

    "await the initial offset write and seed it only once across materializations" in {
      val initialSave = Promise[Done]()
      val store = new DeferredInitialOffsetStore(initialSave.future)
      val handled = createTestProbe[Int]()
      val handlerStopped = new AtomicBoolean(false)
      val projection = TestProjection(
        projectionId,
        finiteSource,
        () =>
          new Handler[Int] {
            override def process(envelope: Int): Future[Done] = {
              handled.ref ! envelope
              Future.successful(Done)
            }

            override def stop(): Future[Done] = {
              handlerStopped.set(true)
              Future.successful(Done)
            }
          }).withStartOffset(3).withOffsetStoreFactory(() => store)

      val (completed, sink) = projection.mappedSource().toMat(TestSink[Done]())(Keep.both).run()
      try {
        sink.request(2).expectNoMessage(100.millis)
        initialSave.success(Done)
        sink.expectNext(Done).expectComplete()
        completed.futureValue shouldBe Done
        handlerStopped.get() shouldBe true
      } finally {
        sink.cancel()
        val _ = initialSave.trySuccess(Done)
      }
      handled.expectMessage(4)
      store.allOffsets().map(_._2) shouldBe List(4, 3)

      projectionTestKit.runWithTestSink(projection) { sink =>
        sink.request(1).expectComplete()
      }
      store.allOffsets().map(_._2) shouldBe List(4, 3)
    }

    "not process more envelopes than without a pending initial offset write" in {
      def processedOnFirstRequest(initialSave: Future[Done])(completeSave: => Unit): Int = {
        val processed = createTestProbe[Int]()
        val sourceProvider = TestSourceProvider(Source(4 to 100), (i: Int) => i)
          .withStartSourceFrom((last, current) => current <= last)
        val projection = TestProjection(
          projectionId,
          sourceProvider,
          () =>
            new Handler[Int] {
              override def process(envelope: Int): Future[Done] = {
                processed.ref ! envelope
                Future.successful(Done)
              }
            }).withStartOffset(3).withOffsetStoreFactory(() => new DeferredInitialOffsetStore(initialSave))

        val sink = projection.mappedSource().runWith(TestSink[Done]())
        try {
          sink.request(1)
          completeSave
          sink.expectNext(Done)
          // the stages of the core stream may process a few envelopes ahead of the demand
          processed.receiveMessages(1)
          Iterator
            .continually(Try(processed.receiveMessage(300.millis)))
            .takeWhile(_.isSuccess)
            .size + 1
        } finally sink.cancel()
      }

      val initialSave = Promise[Done]()
      val withoutPendingWrite = processedOnFirstRequest(Future.successful(Done))(())
      val withPendingWrite = processedOnFirstRequest(initialSave.future)(initialSave.success(Done))
      withPendingWrite shouldBe withoutPendingWrite
    }

    for (terminate <- List("stopped", "cancelled")) {
      s"not start the handler if $terminate before the initial offset write completes" in {
        val initialSave = Promise[Done]()
        val store = new DeferredInitialOffsetStore(initialSave.future)
        val started = createTestProbe[Done]()
        val projection = TestProjection(
          projectionId,
          finiteSource,
          () =>
            new Handler[Int] {
              override def start(): Future[Done] = {
                started.ref ! Done
                Future.successful(Done)
              }

              override def process(envelope: Int): Future[Done] = Future.successful(Done)
            })
          .withStartOffset(3)
          .withOffsetStoreFactory(() => store)

        try {
          if (terminate == "stopped") {
            val running = projection.run()
            running.stop().futureValue shouldBe Done
          } else {
            val (completed, sink) = projection.mappedSource().toMat(TestSink[Done]())(Keep.both).run()
            sink.request(1)
            sink.cancel()
            completed.futureValue shouldBe Done
          }

          initialSave.success(Done)
          store.initialWrite.future.futureValue shouldBe Done
          started.expectNoMessage(200.millis)
        } finally {
          val _ = initialSave.trySuccess(Done)
        }
      }
    }

    "fail the stream if the initial offset write fails" in {
      val failure = new IllegalStateException("Cannot seed the offset")
      val initialSave = Promise[Done]()
      val store = new DeferredInitialOffsetStore(initialSave.future)
      val handlerStarted = new AtomicBoolean(false)
      val observedStatus = createTestProbe[Option[Throwable]]()
      val observer = new StatusObserver[Int] {
        override def started(id: ProjectionId): Unit = observedStatus.ref ! None
        override def stopped(id: ProjectionId): Unit = observedStatus.ref ! None
        override def failed(id: ProjectionId, cause: Throwable): Unit = observedStatus.ref ! Some(cause)
        override def beforeProcess(id: ProjectionId, envelope: Int): Unit = ()
        override def afterProcess(id: ProjectionId, envelope: Int): Unit = ()
        override def offsetProgress(id: ProjectionId, envelope: Int): Unit = ()
        override def error(id: ProjectionId, envelope: Int, cause: Throwable, strategy: HandlerRecoveryStrategy): Unit =
          ()
      }
      val projection = TestProjection(
        projectionId,
        finiteSource,
        () =>
          new Handler[Int] {
            override def start(): Future[Done] = {
              handlerStarted.set(true)
              Future.successful(Done)
            }

            override def process(envelope: Int): Future[Done] = Future.successful(Done)
          })
        .withStartOffset(3)
        .withOffsetStoreFactory(() => store)
        .withStatusObserver(observer)
      val (completed, sink) = projection.mappedSource().toMat(TestSink[Done]())(Keep.both).run()
      try {
        sink.request(1)
        initialSave.failure(failure)
        (sink.expectError() should be).theSameInstanceAs(failure)
        (completed.failed.futureValue should be).theSameInstanceAs(failure)
        handlerStarted.get() shouldBe false
        observedStatus.expectMessage(Some(failure))
      } finally {
        sink.cancel()
      }
    }
  }
}
