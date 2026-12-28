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

package org.apache.pekko.projection.grpc.producer.javadsl

import org.apache.pekko
import pekko.annotation.ApiMayChange
import pekko.persistence.query.typed.EventEnvelope
import pekko.projection.grpc.producer.scaladsl

import java.util.Optional
import java.util.concurrent.CompletionStage
import java.util.function.{ Function => JFunction }

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.FutureConverters._
import scala.jdk.OptionConverters._
import scala.reflect.ClassTag

@ApiMayChange
@FunctionalInterface
trait Mapper[A, B] {
  def apply(event: A, metadata: Optional[Any]): CompletionStage[Optional[B]]

}

@ApiMayChange
object Transformation {

  /**
   * Starting point for registering event transformations. Use `Transformation.identity()` to publish events unchanged.
   */
  val empty: Transformation = new Transformation(scaladsl.EventProducer.Transformation.empty)

  /**
   * No transformation. Pass through each event as is.
   */
  val identity: Transformation = new Transformation(scaladsl.EventProducer.Transformation.identity)

}

/**
 * Transformation of events to the external (public) representation.
 * Events can be excluded by mapping them to `Optional.empty`.
 *
 * Not for direct construction, use [[Transformation.empty]] as starting point and register
 * mappers to build your needed Transformation
 */
@ApiMayChange
final class Transformation private[pekko] (private[pekko] val delegate: scaladsl.EventProducer.Transformation) {

  def registerAsyncMapper[A, B](
      inputEventClass: Class[A],
      f: JFunction[? >: A, ? <: CompletionStage[? <: Optional[? <: B]]]): Transformation = {
    implicit val ct: ClassTag[A] = ClassTag(inputEventClass)
    new Transformation(delegate.registerAsyncMapper[A, B](event => toFutureOption[B](f.apply(event))))
  }

  def registerMapper[A, B](
      inputEventClass: Class[A],
      f: JFunction[? >: A, ? <: Optional[? <: B]]): Transformation = {
    implicit val ct: ClassTag[A] = ClassTag(inputEventClass)
    new Transformation(delegate.registerMapper[A, B](event => toOption[B](f.apply(event))))
  }

  def registerAsyncEnvelopeMapper[A, B](
      inputEventClass: Class[A],
      f: JFunction[? >: EventEnvelope[A], ? <: CompletionStage[? <: Optional[? <: B]]]): Transformation = {
    implicit val ct: ClassTag[A] = ClassTag(inputEventClass)
    new Transformation(delegate.registerAsyncEnvelopeMapper[A, B](envelope => toFutureOption[B](f.apply(envelope))))
  }

  /**
   * Register a synchronous mapper that can read the event envelope, including its metadata.
   * Return an empty `Optional` to omit the event. The mapper must not block.
   *
   * @since 2.0.0
   */
  def registerEnvelopeMapper[A, B](
      inputEventClass: Class[A],
      mapEnvelope: JFunction[? >: EventEnvelope[A], ? <: Optional[? <: B]]): Transformation = {
    implicit val inputClassTag: ClassTag[A] = ClassTag(inputEventClass)
    new Transformation(delegate.registerEnvelopeMapper[A, B] { envelope =>
      toOption[B](mapEnvelope.apply(envelope))
    })
  }

  def registerAsyncOrElseMapper(f: JFunction[AnyRef, ? <: CompletionStage[? <: Optional[?]]]): Transformation = {
    new Transformation(
      delegate.registerAsyncOrElseMapper(event => toFutureOption[Any](f.apply(event.asInstanceOf[AnyRef]))))
  }

  def registerOrElseMapper(f: JFunction[AnyRef, ? <: Optional[?]]): Transformation = {
    new Transformation(delegate.registerOrElseMapper(event => toOption[Any](f.apply(event.asInstanceOf[AnyRef]))))
  }

  def registerAsyncEnvelopeOrElseMapper(
      f: JFunction[? >: EventEnvelope[Any], ? <: CompletionStage[? <: Optional[?]]]): Transformation = {
    new Transformation(delegate.registerAsyncEnvelopeOrElseMapper(envelope => toFutureOption[Any](f.apply(envelope))))
  }

  private def toOption[B](result: Optional[?]): Option[B] =
    result.asInstanceOf[Optional[B]].toScala

  private def toFutureOption[B](result: CompletionStage[? <: Optional[?]]): Future[Option[B]] =
    result.asScala.map(toOption[B])(ExecutionContext.parasitic)
}
