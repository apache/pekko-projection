/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.internal

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.actor.typed.Behavior
import pekko.actor.typed.BehaviorInterceptor
import pekko.actor.typed.PostStop
import pekko.actor.typed.Signal
import pekko.actor.typed.TypedActorContext
import pekko.actor.typed.scaladsl.Behaviors
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.projection.grpc.consumer.ConsumerFilter.ConsumerFilterSettings

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class ConsumerFilterRegistrySpec
    extends ScalaTestWithActorTestKit
    with AnyWordSpecLike
    with Matchers
    with TestData
    with LogCapturing {

  private val consumerFilterSettings = ConsumerFilterSettings(system)

  private var streamIdCounter = 0
  def nextStreamId(): String = {
    streamIdCounter += 1
    s"stream$streamIdCounter"
  }

  "ConsumerFilterRegistry" must {
    "get filter" in {
      val streamId = nextStreamId()
      val registry = spawn(ConsumerFilterRegistry(consumerFilterSettings))

      val currentProbe = createTestProbe[ConsumerFilter.CurrentFilter]()
      registry ! ConsumerFilter.GetFilter(streamId, currentProbe.ref)
      currentProbe.expectMessage(ConsumerFilter.CurrentFilter(streamId, Nil))

      val filter1 = Vector(ConsumerFilter.ExcludeEntityIds(Set("a", "c")))
      registry ! ConsumerFilter.UpdateFilter(streamId, filter1)
      registry ! ConsumerFilter.GetFilter(streamId, currentProbe.ref)
      currentProbe.expectMessage(ConsumerFilter.CurrentFilter(streamId, filter1))

      val filter2 =
        Vector(
          ConsumerFilter.ExcludeEntityIds(Set("a", "b")),
          ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))),
          ConsumerFilter.RemoveExcludeEntityIds(Set("c")))

      registry ! ConsumerFilter.UpdateFilter(streamId, filter2)
      registry ! ConsumerFilter.GetFilter(streamId, currentProbe.ref)
      currentProbe.expectMessage(
        ConsumerFilter.CurrentFilter(
          streamId,
          Vector(
            ConsumerFilter.ExcludeEntityIds(Set("a", "b")),
            ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))))))

    }

    "update filter and notify subscriber" in {
      val streamId = nextStreamId()
      val registry = spawn(ConsumerFilterRegistry(consumerFilterSettings))

      val subscriberProbe = createTestProbe[ConsumerFilter.SubscriberCommand]()
      registry ! ConsumerFilter.Subscribe(streamId, Nil, subscriberProbe.ref)

      val filter =
        Vector(
          ConsumerFilter.ExcludeEntityIds(Set("a", "b", "c")),
          ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))))
      registry ! ConsumerFilter.UpdateFilter(streamId, filter)

      subscriberProbe.expectMessage(ConsumerFilter.UpdateFilter(streamId, filter))
    }

    "notify subscriber with diff" in {
      val streamId = nextStreamId()
      val registry = spawn(ConsumerFilterRegistry(consumerFilterSettings))

      val subscriberProbe1 = createTestProbe[ConsumerFilter.SubscriberCommand]()
      registry ! ConsumerFilter.Subscribe(streamId, Nil, subscriberProbe1.ref)

      val filter1 = Vector(ConsumerFilter.ExcludeEntityIds(Set("a", "c")))
      registry ! ConsumerFilter.UpdateFilter(streamId, filter1)
      subscriberProbe1.expectMessage(ConsumerFilter.UpdateFilter(streamId, filter1))

      val filter2 =
        Vector(
          ConsumerFilter.ExcludeEntityIds(Set("a", "b")),
          ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))),
          ConsumerFilter.RemoveExcludeEntityIds(Set("c")))
      registry ! ConsumerFilter.UpdateFilter(streamId, filter2)

      // subscriber1 receives the diff
      subscriberProbe1.expectMessage(
        ConsumerFilter.UpdateFilter(
          streamId,
          Vector(
            ConsumerFilter.ExcludeEntityIds(Set("b")),
            ConsumerFilter.RemoveExcludeEntityIds(Set("c")),
            ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))))))

      // subscriber2 starts from filter2
      val subscriberProbe2 = createTestProbe[ConsumerFilter.SubscriberCommand]()
      registry ! ConsumerFilter.Subscribe(streamId, ConsumerFilter.mergeFilter(filter1, filter2), subscriberProbe2.ref)
      subscriberProbe2.expectNoMessage()

      val filter3 = Vector(ConsumerFilter.ExcludeEntityIds(Set("d")))
      registry ! ConsumerFilter.UpdateFilter(streamId, filter3)
      // diff is sent to both subscribers
      subscriberProbe1.expectMessage(ConsumerFilter.UpdateFilter(streamId, filter3))
      subscriberProbe2.expectMessage(ConsumerFilter.UpdateFilter(streamId, filter3))
    }

    "start diff from init filter" in {
      val streamId = nextStreamId()
      val registry = spawn(ConsumerFilterRegistry(consumerFilterSettings))

      val initFilter = Vector(ConsumerFilter.ExcludeEntityIds(Set("a", "c")))
      registry ! ConsumerFilter.UpdateFilter(streamId, initFilter)

      // before registering the subscriber it would retrieve the init filter
      val currentProbe = createTestProbe[ConsumerFilter.CurrentFilter]()
      registry ! ConsumerFilter.GetFilter(streamId, currentProbe.ref)
      currentProbe.expectMessage(ConsumerFilter.CurrentFilter(streamId, initFilter))

      // that init filter is then included in the Subscribe, to be used as starting point for evaluating
      // the diff for that subscriber
      val subscriberProbe = createTestProbe[ConsumerFilter.SubscriberCommand]()
      registry ! ConsumerFilter.Subscribe(streamId, initFilter, subscriberProbe.ref)

      val filter2 =
        Vector(
          ConsumerFilter.ExcludeEntityIds(Set("a", "b")),
          ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))),
          ConsumerFilter.RemoveExcludeEntityIds(Set("c")))
      registry ! ConsumerFilter.UpdateFilter(streamId, filter2)

      // diff between filter2 and initFilter
      subscriberProbe.expectMessage(
        ConsumerFilter.UpdateFilter(
          streamId,
          Vector(
            ConsumerFilter.ExcludeEntityIds(Set("b")),
            ConsumerFilter.RemoveExcludeEntityIds(Set("c")),
            ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))))))
    }

    "notify new subscriber of diff from concurrent update" in {
      val streamId = nextStreamId()
      val registry = spawn(ConsumerFilterRegistry(consumerFilterSettings))

      val initFilter = Vector(ConsumerFilter.ExcludeEntityIds(Set("a", "c")))
      registry ! ConsumerFilter.UpdateFilter(streamId, initFilter)

      // before registering the subscriber it would retrieve the init filter
      val currentProbe = createTestProbe[ConsumerFilter.CurrentFilter]()
      registry ! ConsumerFilter.GetFilter(streamId, currentProbe.ref)
      currentProbe.expectMessage(ConsumerFilter.CurrentFilter(streamId, initFilter))

      // but it could be updated before it registers
      val filter2 =
        Vector(
          ConsumerFilter.ExcludeEntityIds(Set("a", "b")),
          ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))),
          ConsumerFilter.RemoveExcludeEntityIds(Set("c")))
      registry ! ConsumerFilter.UpdateFilter(streamId, filter2)

      // let the update complete before registering the subscriber, but it will work otherwise as well
      Thread.sleep(1000)

      val subscriberProbe = createTestProbe[ConsumerFilter.SubscriberCommand]()
      registry ! ConsumerFilter.Subscribe(streamId, initFilter, subscriberProbe.ref)

      // diff between filter2 and initFilter
      subscriberProbe.expectMessage(
        ConsumerFilter.UpdateFilter(
          streamId,
          Vector(
            ConsumerFilter.ExcludeEntityIds(Set("b")),
            ConsumerFilter.RemoveExcludeEntityIds(Set("c")),
            ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))))))
    }

    "keep the store and its pending commands when the last subscriber is terminated" in {
      val streamId = nextStreamId()
      val storesStarted = new AtomicInteger
      val storeStopped = createTestProbe[String]()

      def store(
          id: String,
          notifyUpdatesTo: ActorRef[ConsumerFilterRegistry.FilterUpdated]): Behavior[ConsumerFilterStore.Command] = {
        storesStarted.incrementAndGet()
        Behaviors.intercept(() =>
          new BehaviorInterceptor[ConsumerFilterStore.Command, ConsumerFilterStore.Command] {
            override def aroundReceive(
                ctx: TypedActorContext[ConsumerFilterStore.Command],
                msg: ConsumerFilterStore.Command,
                target: BehaviorInterceptor.ReceiveTarget[ConsumerFilterStore.Command])
                : Behavior[ConsumerFilterStore.Command] =
              target(ctx, msg)

            override def aroundSignal(
                ctx: TypedActorContext[ConsumerFilterStore.Command],
                signal: Signal,
                target: BehaviorInterceptor.SignalTarget[ConsumerFilterStore.Command])
                : Behavior[ConsumerFilterStore.Command] = {
              if (signal == PostStop) storeStopped.ref ! id
              target(ctx, signal)
            }
          })(LocalConsumerFilterStore(id, notifyUpdatesTo))
      }

      val registry = spawn(ConsumerFilterRegistry(store _))
      val currentProbe = createTestProbe[ConsumerFilter.CurrentFilter]()

      val subscriberProbe1 = createTestProbe[ConsumerFilter.SubscriberCommand]()
      registry ! ConsumerFilter.Subscribe(streamId, Nil, subscriberProbe1.ref)
      val filter1 = Vector(ConsumerFilter.ExcludeEntityIds(Set("a")))
      registry ! ConsumerFilter.UpdateFilter(streamId, filter1)
      subscriberProbe1.expectMessage(ConsumerFilter.UpdateFilter(streamId, filter1))

      // the stream is restarted and the filter is updated while the last subscriber is stopping
      subscriberProbe1.stop()
      val entityIds = (1 to 200).map(n => s"b$n")
      entityIds.foreach { entityId =>
        registry ! ConsumerFilter.UpdateFilter(streamId, Vector(ConsumerFilter.ExcludeEntityIds(Set(entityId))))
      }
      registry ! ConsumerFilter.GetFilter(streamId, currentProbe.ref)
      val allExcluded = Vector(ConsumerFilter.ExcludeEntityIds(entityIds.toSet + "a"))
      currentProbe.expectMessage(ConsumerFilter.CurrentFilter(streamId, allExcluded))

      // the store is not stopped when the registry has seen that the subscriber is terminated
      storeStopped.expectNoMessage()
      val subscriberProbe2 = createTestProbe[ConsumerFilter.SubscriberCommand]()
      registry ! ConsumerFilter.Subscribe(streamId, allExcluded, subscriberProbe2.ref)
      val filter2 = Vector(ConsumerFilter.ExcludeEntityIds(Set("c")))
      registry ! ConsumerFilter.UpdateFilter(streamId, filter2)
      subscriberProbe2.expectMessage(ConsumerFilter.UpdateFilter(streamId, filter2))
      storesStarted.get shouldBe 1
    }
  }

}
