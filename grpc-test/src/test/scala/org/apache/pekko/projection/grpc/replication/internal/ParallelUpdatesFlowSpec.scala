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

package org.apache.pekko.projection.grpc.replication.internal

import scala.concurrent.Future
import scala.concurrent.Promise

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.TestException
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.query.NoOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.ProjectionContext
import pekko.projection.internal.ProjectionContextImpl
import pekko.stream.ActorAttributes
import pekko.stream.Supervision
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.scaladsl.TestSource

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class ParallelUpdatesFlowSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers {

  "The ParallelUpdatesFlow" should {

    "process envelopes for different persistence ids in parallel" in {
      val processProbe = createTestProbe[(String, Promise[Done])]()
      val (sourceProbe, resultF) = TestSource()
        .viaMat(ParallelUpdatesFlow[AnyRef](4) { envelope =>
          val done = Promise[Done]()
          processProbe ! ((envelope.persistenceId, done))
          done.future
        })(Keep.left)
        .toMat(Sink.seq)(Keep.both)
        .run()

      sourceProbe.sendNext(element("pid1"))
      sourceProbe.sendNext(element("pid2"))
      sourceProbe.sendNext(element("pid3"))
      sourceProbe.sendNext(element("pid4"))

      val messages = processProbe.receiveMessages(4)
      sourceProbe.expectNoMessage() // no demand until previous completed
      messages.foreach(_._2.success(Done))

      sourceProbe.sendNext(element("pid5"))
      sourceProbe.sendNext(element("pid6"))
      sourceProbe.sendNext(element("pid7"))
      sourceProbe.sendNext(element("pid8"))
      val messages2 = processProbe.receiveMessages(4)
      messages2.foreach(_._2.success(Done))

      sourceProbe.sendComplete()
      resultF.futureValue should have size 8
    }

    "start another persistence id behind a pending update without reordering contexts" in {
      val started = createTestProbe[(Long, Promise[Done])]()
      val elements = List(element("a", 1), element("a", 2), element("b", 3))
      val result = Source(elements)
        .via(ParallelUpdatesFlow[AnyRef](3) { envelope =>
          val gate = Promise[Done]()
          started.ref ! ((envelope.sequenceNr, gate))
          gate.future
        })
        .runWith(Sink.seq)

      // A2 cannot run alongside A1. B must nevertheless start before A1 is released.
      val (firstSeqNr, first) = started.receiveMessage()
      firstSeqNr shouldBe 1L
      val (otherSeqNr, other) = started.receiveMessage()
      otherSeqNr shouldBe 3L
      other.success(Done)
      first.success(Done)
      val (secondSeqNr, second) = started.receiveMessage()
      secondSeqNr shouldBe 2L
      second.success(Done)

      result.futureValue shouldBe elements.map { case (_, context) => (Done, context) }
    }

    "run one update at a time across persistence ids when parallelism is one" in {
      val started = createTestProbe[(String, Boolean)]()
      val first = Promise[Done]()
      val elements = List(element("a"), element("b"))
      try {
        val result = Source(elements)
          .via(ParallelUpdatesFlow[AnyRef](1) { envelope =>
            // Observe the gate at invocation, not when the probe reads the message.
            started.ref ! (envelope.persistenceId -> first.isCompleted)
            if (envelope.persistenceId == "a") first.future else Future.successful(Done)
          })
          .runWith(Sink.seq)

        started.expectMessage("a" -> false)
        started.expectNoMessage()
        first.success(Done)
        started.expectMessage("b" -> true)
        result.futureValue shouldBe elements.map { case (_, context) => (Done, context) }
      } finally first.trySuccess(Done)
    }

    "handle immediate complete" in {
      Source.empty
        .via(ParallelUpdatesFlow[AnyRef](4) { _ => throw TestException("boom") })
        .runWith(Sink.ignore)
        .futureValue
    }

    "fail if the update throws even with a resuming outer stream" in {
      val failure = TestException("update threw")
      val result = Source.single(element("a"))
        .via(ParallelUpdatesFlow[AnyRef](3)(_ => throw failure))
        .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
        .runWith(Sink.ignore)
      result.failed.futureValue shouldBe failure
    }

    "fail on an asynchronous update failure even if an earlier update is outstanding" in {
      val failure = TestException("update failed")
      val outstanding = Promise[Done]()
      val failing = Promise[Done]()
      val started = createTestProbe[String]()
      try {
        val result = Source(List(element("a"), element("b")))
          .via(ParallelUpdatesFlow[AnyRef](2) { envelope =>
            started.ref ! envelope.persistenceId
            if (envelope.persistenceId == "a") outstanding.future else failing.future
          })
          .withAttributes(ActorAttributes.supervisionStrategy(Supervision.resumingDecider))
          .runWith(Sink.ignore)
        started.expectMessage("a")
        started.expectMessage("b")
        failing.failure(failure)
        result.failed.futureValue shouldBe failure
      } finally outstanding.trySuccess(Done)
    }
  }

  private def element(pid: String, sequenceNr: Long = 1L): (EventEnvelope[AnyRef], ProjectionContext) = {
    val env = EventEnvelope[AnyRef](NoOffset, pid, sequenceNr, "event", 0L, "entity", 0)
    (env, ProjectionContextImpl(sequenceNr, env, null))
  }
}
