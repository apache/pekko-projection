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

package org.apache.pekko.projection.grpc.consumer.javadsl

import java.util.Optional
import java.util.function.{ Function => JFunction }
import java.util.{ Set => JSet }

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.reflect.ClassTag

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.annotation.InternalApi
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.grpc.consumer.scaladsl

/**
 * @since 2.0.0
 */
@ApiMayChange
object Transformation {

  /**
   * No transformation. Pass through each event as is. This is also the starting point for registering
   * transformations. Events without a registered transformation are passed through as is.
   */
  val identity: Transformation =
    new Transformation(scaladsl.EventProducerPushDestination.Transformation.identity)

  /**
   * INTERNAL API
   */
  @InternalApi
  private[pekko] def adapted(delegate: scaladsl.EventProducerPushDestination.Transformation): Transformation =
    new Transformation(delegate)
}

/**
 * Transformation of incoming pushed events from the producer to the internal representation stored in the journal
 * and seen by local projections. Start from [[Transformation.identity]] when defining transformations.
 *
 * Several transformations can be registered for the same type of event, and they are then applied in the order that
 * they were registered. The type is the type of the event from the producer, so a transformation that is registered
 * after a transformation of the payload must be able to handle the transformed event. No more transformations are
 * applied to the payload and the tags after the event has been excluded.
 *
 * @since 2.0.0
 */
@ApiMayChange
final class Transformation private (
    private[pekko] val delegate: scaladsl.EventProducerPushDestination.Transformation) {

  /**
   * Add or replace tags for incoming events
   */
  def registerTagMapper[A](
      inputEventClass: Class[A],
      f: JFunction[? >: EventEnvelope[A], ? <: JSet[String]]): Transformation = {
    implicit val ct: ClassTag[A] = ClassTag(inputEventClass)
    new Transformation(delegate.registerTagMapper[A](envelope => f(envelope).asScala.toSet))
  }

  /**
   * Transform incoming persistence ids, care must be taken to produce a valid persistence id and to always map the
   * same incoming persistence id to the same stored persistence id to not introduce gaps in the sequence numbers
   * and break consuming projections.
   *
   * Note that the function is also called for events that have been filtered, and those have no payload.
   */
  def registerPersistenceIdMapper(
      system: ActorSystem[?],
      f: JFunction[? >: EventEnvelope[Any], String]): Transformation =
    new Transformation(delegate.registerPersistenceIdMapper(envelope => f(envelope))(system))

  /**
   * Transform incoming event payloads.
   *
   * Events can be excluded by mapping the payload to `Optional.empty`.
   */
  def registerMapper[A, B](
      inputEventClass: Class[A],
      f: JFunction[? >: A, ? <: Optional[? <: B]]): Transformation = {
    implicit val ct: ClassTag[A] = ClassTag(inputEventClass)
    new Transformation(delegate.registerMapper[A, Any](event => toOption(f(event))))
  }

  /**
   * Transform incoming event payloads, with access to the entire envelope for additional metadata.
   *
   * Events can be excluded by mapping the payload to `Optional.empty`.
   */
  def registerEnvelopeMapper[A, B](
      inputEventClass: Class[A],
      f: JFunction[? >: EventEnvelope[A], ? <: Optional[? <: B]]): Transformation = {
    implicit val ct: ClassTag[A] = ClassTag(inputEventClass)
    new Transformation(delegate.registerEnvelopeMapper[A, Any](envelope => toOption(f(envelope))))
  }

  /**
   * Transform all incoming event payloads, after the transformations that are registered for a specific type.
   *
   * Events can be excluded by mapping the payload to `Optional.empty`.
   */
  def registerOrElsePayloadMapper(f: JFunction[? >: EventEnvelope[Any], ? <: Optional[?]]): Transformation =
    new Transformation(delegate.registerOrElsePayloadMapper(envelope => toOption(f(envelope))))

  private def toOption(result: Optional[?]): Option[Any] =
    result.asInstanceOf[Optional[Any]].toScala

}
