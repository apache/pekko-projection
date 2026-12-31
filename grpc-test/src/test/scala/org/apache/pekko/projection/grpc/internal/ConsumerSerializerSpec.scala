/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2020-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.internal

import java.util.Base64

import org.apache.pekko
import pekko.actor.Address
import pekko.actor.ExtendedActorSystem
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.scaladsl.adapter._
import pekko.cluster.UniqueAddress
import pekko.cluster.ddata.SelfUniqueAddress
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.serialization.SerializationExtension

import org.scalatest.wordspec.AnyWordSpecLike

class ConsumerSerializerSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with LogCapturing {

  private val classicSystem = system.toClassic
  private val serializer = new ConsumerSerializer(classicSystem.asInstanceOf[ExtendedActorSystem])

  private val node1 = SelfUniqueAddress(UniqueAddress(Address("pekko", system.name, "node1", 7335), 1L))
  private val node2 = SelfUniqueAddress(UniqueAddress(Address("pekko", system.name, "node2", 7335), 2L))

  private val filter1 =
    Vector(
      ConsumerFilter.ExcludeTags(Set("t1", "t2")),
      ConsumerFilter.IncludeTags(Set("t3", "t4")),
      ConsumerFilter.ExcludeRegexEntityIds(Set("all.*")),
      ConsumerFilter.IncludeRegexEntityIds(Set(".*org.apache.pekko.*")),
      ConsumerFilter.ExcludeEntityIds(Set("a", "b", "c")),
      ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))))

  private val filter2 =
    Vector(
      ConsumerFilter.RemoveExcludeTags(Set("t2")),
      ConsumerFilter.RemoveIncludeTags(Set("t4")),
      ConsumerFilter.ExcludeEntityIds(Set("d")),
      ConsumerFilter.RemoveExcludeEntityIds(Set("c")),
      ConsumerFilter.RemoveIncludeEntityIds(Set("b")),
      ConsumerFilter.RemoveExcludeRegexEntityIds(Set("all.*")))

  private val filter3 =
    Vector(ConsumerFilter.IncludeEntityIds(Set(ConsumerFilter.EntityIdOffset("b", 1))))

  private val filter4 =
    Vector(ConsumerFilter.RemoveIncludeEntityIds(Set("b")))

  "ConsumerSerializer" must {

    "read a consumer filter written before topic criteria were introduced" in {
      // Serialized by the previous ConsumerSerializer with IncludeTags(Set("legacy-tag")).
      val legacy = Base64.getDecoder.decode(
        "H4sIAAAAAAAA/+Ni4mIQ8uCS4ZLiEuPi4mLNy09JNRRYbinKyMDAIAvEDAKMQnhlpbhyUtMTkyt1SxLTpYCmKQGxFhAbsXABSQBCBHu+YAAAAA==")
      val restored = serializer.fromBinary(legacy, "A").asInstanceOf[DdataConsumerFilterStore.State]
      restored.toFilterCriteria shouldBe Seq(ConsumerFilter.IncludeTags(Set("legacy-tag")))
      restored.includeTopics.isEmpty shouldBe true
    }

    "preserve topic criteria while pruning the node that added them" in {
      val topics = Seq(ConsumerFilter.IncludeTopics(Set("park/#")))
      val initial = DdataConsumerFilterStore.State.empty.updated(topics)(node1)
      initial.modifiedByNodes shouldBe Set(node1.uniqueAddress)
      initial.needPruningFrom(node1.uniqueAddress) shouldBe true
      verifySerialization(initial)

      val pruned = initial.prune(node1.uniqueAddress, node2.uniqueAddress).pruningCleanup(node1.uniqueAddress)
      pruned.needPruningFrom(node1.uniqueAddress) shouldBe false
      pruned.toFilterCriteria shouldBe topics
      val removed = pruned.updated(Seq(ConsumerFilter.RemoveIncludeTopics(Set("park/#"))))(node2)
      removed.toFilterCriteria shouldBe Nil
      verifySerialization(removed)
    }

    Seq(
      "empty ConsumerFilterStore.State" -> DdataConsumerFilterStore.State.empty,
      "ConsumerFilterStore.State with filter" -> DdataConsumerFilterStore.State.empty.updated(filter1)(node1),
      "ConsumerFilterStore.State with filter updated from two nodes" ->
      DdataConsumerFilterStore.State.empty
        .updated(filter1)(node1)
        .updated(filter2)(node2),
      "empty after updates ConsumerFilterStore.State" ->
      DdataConsumerFilterStore.State.empty
        .updated(filter3)(node1)
        .updated(filter4)(node1),
      "ConsumerFilterKey" -> DdataConsumerFilterStore.ConsumerFilterKey("abc")).foreach {
      case (scenario, item) =>
        s"resolve serializer for $scenario" in {
          val serializer = SerializationExtension(classicSystem)
          serializer.serializerFor(item.getClass).getClass should be(classOf[ConsumerSerializer])
        }

        s"serialize and de-serialize $scenario" in {
          verifySerialization(item)
        }
    }
  }

  def verifySerialization(msg: AnyRef): Unit = {
    serializer.fromBinary(serializer.toBinary(msg), serializer.manifest(msg)) should be(msg)
  }

}
