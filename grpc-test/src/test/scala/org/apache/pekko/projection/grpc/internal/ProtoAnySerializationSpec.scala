/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2022-2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.grpc.internal

import java.nio.charset.StandardCharsets
import java.time.Instant

import com.example.shoppingcart.AddLineItem
import com.example.shoppingcart.ShoppingcartApiProto
import com.google.protobuf.ByteString
import com.google.protobuf.any.{ Any => ScalaPbAny }
import com.google.protobuf.{ Any => PbAny }

import org.apache.pekko
import pekko.actor.Address
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.projection.grpc.internal.proto.TestEvent
import pekko.projection.grpc.internal.proto.TestProto
import pekko.serialization.SerializationExtension
import pekko.serialization.Serializers

import org.scalatest.wordspec.AnyWordSpecLike

class ProtoAnySerializationSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with LogCapturing {

  private val serializationJava =
    new ProtoAnySerialization(
      system,
      List(
        TestProto.javaDescriptor,
        ShoppingcartApiProto.javaDescriptor,
        com.google.protobuf.TimestampProto.getDescriptor),
      ProtoAnySerialization.Prefer.Java)

  private val serializationScala =
    new ProtoAnySerialization(
      system,
      List(
        TestProto.javaDescriptor,
        ShoppingcartApiProto.javaDescriptor,
        com.google.protobuf.timestamp.TimestampProto.javaDescriptor,
        com.google.protobuf.any.AnyProto.javaDescriptor),
      ProtoAnySerialization.Prefer.Scala)

  private val akkaSerialization = SerializationExtension(system.classicSystem)

  private val addLineItem = AddLineItem(name = "item", productId = "id", quantity = 10)

  // must be the same as if the deserialized event had been serialized by the journal
  private def shouldHaveSameSerializedEvent(serialization: ProtoAnySerialization, pbAny: ScalaPbAny, event: AnyRef) = {
    val serializedEvent = serialization.toSerializedEvent(pbAny).get
    val serializer = akkaSerialization.findSerializerFor(event)
    serializedEvent.serializerId shouldBe serializer.identifier
    serializedEvent.serializerManifest shouldBe Serializers.manifestFor(serializer, event)
    serializedEvent.bytes shouldBe serializer.toBinary(event)
    akkaSerialization
      .deserialize(serializedEvent.bytes, serializedEvent.serializerId, serializedEvent.serializerManifest)
      .get shouldBe event
  }

  "ProtoAnySerialization" must {
    "serialize and deserialize Java proto message" in {
      val instant = Instant.now()
      val event =
        com.google.protobuf.Timestamp
          .newBuilder()
          .setSeconds(instant.getEpochSecond)
          .setNanos(17)
          .build()
      val pbAny = serializationJava.serialize(event)
      pbAny.typeUrl shouldBe "type.googleapis.com/google.protobuf.Timestamp"
      val deserializedEvent = serializationJava.deserialize(pbAny)
      deserializedEvent.getClass shouldBe classOf[com.google.protobuf.Timestamp]
      deserializedEvent shouldBe event
      shouldHaveSameSerializedEvent(serializationJava, pbAny, event)
    }

    "encode and decode ScalaPb proto message" in {
      val event = TestEvent("cart1", "item1", 17)
      val pbAny = serializationScala.serialize(event)
      pbAny.typeUrl shouldBe "type.googleapis.com/org.apache.pekko.projection.grpc.internal.TestEvent"
      val deserializedEvent = serializationScala.deserialize(pbAny)
      deserializedEvent shouldBe event
      shouldHaveSameSerializedEvent(serializationScala, pbAny, event)
    }

    "pass through Java proto Any" in {
      val value = "hello"
      val typeUrl = "type.my.io/custom"
      val event = PbAny
        .newBuilder()
        .setTypeUrl(typeUrl)
        .setValue(ByteString.copyFrom(value, StandardCharsets.UTF_8))
        .build()
      val pbAny = serializationJava.serialize(event)
      pbAny.typeUrl shouldBe typeUrl
      val deserializedEvent =
        serializationJava.deserialize(pbAny).asInstanceOf[PbAny]
      deserializedEvent.getTypeUrl shouldBe typeUrl
      deserializedEvent.getValue.toString(StandardCharsets.UTF_8) shouldBe value
      serializationJava.toSerializedEvent(pbAny) shouldBe None
    }

    "pass through ScalaPb Any and decode it as preferred Any Any" in {
      val value = "hello"
      val typeUrl = "type.my.io/custom"
      val event =
        ScalaPbAny(typeUrl, ByteString.copyFrom(value, StandardCharsets.UTF_8))
      val pbAny = serializationScala.serialize(event)
      pbAny.typeUrl shouldBe typeUrl

      val deserializedEventScala =
        serializationScala.deserialize(pbAny).asInstanceOf[ScalaPbAny]
      deserializedEventScala.typeUrl shouldBe typeUrl
      deserializedEventScala.value.toString(StandardCharsets.UTF_8) shouldBe value

      val deserializedEventJava =
        serializationJava.deserialize(pbAny).asInstanceOf[PbAny]
      deserializedEventJava.getTypeUrl shouldBe typeUrl
      deserializedEventJava.getValue.toString(StandardCharsets.UTF_8) shouldBe value
      serializationScala.toSerializedEvent(pbAny) shouldBe None
      serializationJava.toSerializedEvent(pbAny) shouldBe None
    }

    "pass through Java proto Any with Google typeUrl" in {
      val instant = Instant.now()
      val value =
        com.google.protobuf.Timestamp
          .newBuilder()
          .setSeconds(instant.getEpochSecond)
          .setNanos(17)
          .build()
      val typeUrl = "type.googleapis.com/google.protobuf.Timestamp"
      val event = PbAny
        .newBuilder()
        .setTypeUrl(typeUrl)
        .setValue(value.toByteString)
        .build()
      val pbAny = serializationJava.serialize(event)
      pbAny.typeUrl shouldBe "type.googleapis.com/google.protobuf.Any" // wrapped
      val deserializedEvent = serializationJava.deserialize(pbAny).asInstanceOf[PbAny]
      deserializedEvent.getTypeUrl shouldBe typeUrl
      com.google.protobuf.Timestamp.parseFrom(deserializedEvent.getValue) shouldBe value
      serializationJava.toSerializedEvent(pbAny) shouldBe None
    }

    "pass through ScalaPb Any with Google typeUrl" in {
      val value = TestEvent("cart1", "item1", 17)
      val typeUrl = "type.googleapis.com/TestEvent"
      val event =
        ScalaPbAny(typeUrl, value.toByteString)
      val pbAny = serializationScala.serialize(event)
      pbAny.typeUrl shouldBe "type.googleapis.com/google.protobuf.Any" // wrapped

      val deserializedEvent =
        serializationScala.deserialize(pbAny).asInstanceOf[ScalaPbAny]
      deserializedEvent.typeUrl shouldBe typeUrl
      TestEvent.parseFrom(deserializedEvent.value.toByteArray) shouldBe value
      serializationScala.toSerializedEvent(pbAny) shouldBe None
    }

    "encode and decode with Pekko serialization with string manifest" in {
      val event = Address("pekko", system.name, "localhost", 7335)
      val pbAny = serializationJava.serialize(event)
      val serializer = akkaSerialization.findSerializerFor(event)
      // no manifest for String serializer
      pbAny.typeUrl shouldBe s"ser.pekko.io/${serializer.identifier}:${Serializers
          .manifestFor(serializer, event)}"

      val deserializedEvent = serializationJava.deserialize(pbAny)
      deserializedEvent shouldBe event
      shouldHaveSameSerializedEvent(serializationJava, pbAny, event)
    }

    "encode and decode with Pekko serialization without string manifest" in {
      val event = "e1"
      val pbAny = serializationJava.serialize(event)
      val serializer = akkaSerialization.findSerializerFor(event)
      // no manifest for String serializer
      pbAny.typeUrl shouldBe s"ser.pekko.io/${serializer.identifier}"

      val deserializedEvent = serializationJava.deserialize(pbAny)
      deserializedEvent shouldBe event
      shouldHaveSameSerializedEvent(serializationJava, pbAny, event)
    }

    "not convert to serialized event when the serializer or the message type is unknown" in {
      serializationJava.toSerializedEvent(ScalaPbAny("ser.pekko.io/987654321:manifest", ByteString.EMPTY)) shouldBe None
      serializationJava.toSerializedEvent(ScalaPbAny("type.googleapis.com/unknown.Type", ByteString.EMPTY)) shouldBe
      None
    }

    "support se/deserializing java protobufs" in {
      val any = serializationJava.encode(addLineItem)
      any.typeUrl should ===("type.googleapis.com/" + AddLineItem.scalaDescriptor.fullName)
      serializationJava.decodeMessage(any) should ===(addLineItem)
    }

  }

}
