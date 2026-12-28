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

package org.apache.pekko.projection.testkit.internal

import java.util.function.Supplier

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.util.Try

import org.apache.pekko
import pekko.Done
import pekko.actor.typed.ActorSystem
import pekko.annotation.InternalApi
import pekko.event.Logging
import pekko.event.LoggingAdapter
import pekko.projection.ProjectionId
import pekko.projection.RunningProjection
import pekko.projection.StatusObserver
import pekko.projection.internal.ActorHandlerInit
import pekko.projection.internal.HandlerStrategy
import pekko.projection.internal.InternalProjectionState
import pekko.projection.internal.OffsetStrategy
import pekko.projection.internal.ProjectionSettings
import pekko.projection.internal.SettingsImpl
import pekko.projection.scaladsl.SourceProvider
import pekko.projection.testkit.javadsl
import pekko.projection.testkit.scaladsl.TestOffsetStore
import pekko.projection.testkit.scaladsl.TestProjection
import pekko.stream.Attributes
import pekko.stream.NeverMaterializedException
import pekko.stream.RestartSettings
import pekko.stream.SharedKillSwitch
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Source

/**
 * INTERNAL API
 */
@InternalApi
private[projection] class TestProjectionImpl[Offset, Envelope] private[projection] (
    val projectionId: ProjectionId,
    val sourceProvider: SourceProvider[Offset, Envelope],
    val handlerStrategy: HandlerStrategy,
    val offsetStrategy: OffsetStrategy,
    val statusObserver: StatusObserver[Envelope],
    val offsetStoreFactory: () => TestOffsetStore[Offset],
    val startOffset: Option[Offset])
    extends TestProjection[Offset, Envelope]
    with pekko.projection.testkit.javadsl.TestProjection[Offset, Envelope]
    with SettingsImpl[TestProjectionImpl[Offset, Envelope]] {

  // singleton state is ok because restart strategies not supported.
  // also keeps in memory offset table alive.
  private var _state: Option[TestInternalProjectionState[Offset, Envelope]] = None

  private def copy(
      projectionId: ProjectionId = projectionId,
      sourceProvider: SourceProvider[Offset, Envelope] = sourceProvider,
      handlerStrategy: HandlerStrategy = handlerStrategy,
      offsetStrategy: OffsetStrategy = offsetStrategy,
      statusObserver: StatusObserver[Envelope] = statusObserver,
      offsetStoreFactory: () => TestOffsetStore[Offset] = offsetStoreFactory,
      startOffset: Option[Offset] = startOffset): TestProjectionImpl[Offset, Envelope] =
    new TestProjectionImpl(
      projectionId,
      sourceProvider,
      handlerStrategy,
      offsetStrategy,
      statusObserver,
      offsetStoreFactory,
      startOffset)

  override def withStatusObserver(observer: StatusObserver[Envelope]): TestProjectionImpl[Offset, Envelope] =
    copy(statusObserver = observer)

  def withStartOffset(offset: Offset): TestProjectionImpl[Offset, Envelope] = copy(startOffset = Some(offset))

  def withOffsetStoreFactory(factory: () => TestOffsetStore[Offset]): TestProjectionImpl[Offset, Envelope] =
    copy(offsetStoreFactory = factory)

  override def withOffsetStoreFactory(factory: Supplier[? <: pekko.projection.testkit.javadsl.TestOffsetStore[Offset]])
      : javadsl.TestProjection[Offset, Envelope] =
    withOffsetStoreFactory(() => new TestOffsetStoreAdapter(factory.get()))

  @InternalApi
  private[projection] def withOffsetStrategy(strategy: OffsetStrategy): TestProjectionImpl[Offset, Envelope] =
    copy(offsetStrategy = strategy)

  // FIXME: Should any of the following settings be exposed by the TestProjection?
  final override def withRestartBackoffSettings(restartBackoff: RestartSettings): TestProjectionImpl[Offset, Envelope] =
    this
  override def withSaveOffset(
      afterEnvelopes: Int,
      afterDuration: FiniteDuration): TestProjectionImpl[Offset, Envelope] =
    this
  override def withGroup(
      groupAfterEnvelopes: Int,
      groupAfterDuration: FiniteDuration): TestProjectionImpl[Offset, Envelope] = this

  /**
   * INTERNAL API
   */
  @InternalApi
  private[projection] def actorHandlerInit[T]: Option[ActorHandlerInit[T]] = handlerStrategy.actorHandlerInit

  /**
   * INTERNAL API: To control the [[pekko.projection.internal.InternalProjectionState]] used in the projection.
   */
  @InternalApi
  private[projection] def newState(implicit system: ActorSystem[?]): TestInternalProjectionState[Offset, Envelope] =
    new TestInternalProjectionState(
      projectionId,
      sourceProvider,
      handlerStrategy,
      offsetStrategy,
      statusObserver,
      offsetStoreFactory(),
      startOffset)

  private def state(implicit system: ActorSystem[?]): TestInternalProjectionState[Offset, Envelope] = {
    if (_state.isEmpty) _state = Some(newState)
    _state.get
  }

  override def run()(implicit system: ActorSystem[?]): RunningProjection = state.newRunningInstance()

  /**
   * INTERNAL API
   */
  @InternalApi
  private[projection] def mappedSource()(implicit system: ActorSystem[?]): Source[Done, Future[Done]] =
    state.mappedSource()
}

/**
 * INTERNAL API
 * This internal class will hold the KillSwitch that is needed
 * when building the mappedSource and when running the projection (to stop)
 */
@InternalApi
private[projection] class TestInternalProjectionState[Offset, Envelope](
    projectionId: ProjectionId,
    sourceProvider: SourceProvider[Offset, Envelope],
    handlerStrategy: HandlerStrategy,
    offsetStrategy: OffsetStrategy,
    statusObserver: StatusObserver[Envelope],
    offsetStore: TestOffsetStore[Offset],
    startOffset: Option[Offset])(implicit val system: ActorSystem[?])
    extends InternalProjectionState[Offset, Envelope](
      projectionId,
      sourceProvider,
      offsetStrategy,
      handlerStrategy,
      statusObserver,
      ProjectionSettings(system)) {

  override implicit val executionContext: ExecutionContext = system.executionContext

  // Seed the store once per projection state, not on every materialization.
  private val initialOffsetWrite = startOffset.map(offset => offsetStore.saveOffset(projectionId, offset))

  override val logger: LoggingAdapter =
    Logging(system.classicSystem, classOf[TestInternalProjectionState[Offset, Envelope]])

  override def mappedSource(): Source[Done, Future[Done]] =
    initialOffsetWrite match {
      case Some(write) if !write.value.exists(_.isSuccess) =>
        // Construct the core stream only after the seed signal arrives, not in a Future callback
        // that could start the handler after this stream was cancelled.
        val afterWrite = Flow[Done]
          .flatMapPrefixMat(1) { prefix =>
            val next =
              if (prefix.nonEmpty) super.mappedSource()
              else Source.empty[Done].mapMaterializedValue(_ => Future.successful(Done))
            // Not concatMat, which prefetches an element from the core stream before there is demand for it.
            Flow[Done].concatLazyMat(next)(Keep.right)
          }(Keep.right)
          .addAttributes(Attributes(Attributes.NestedMaterializationCancellationPolicy.EagerCancellation))

        Source
          .future(write.map(_ => Done)(ExecutionContext.parasitic))
          .mapError { case cause =>
            // The core stream is not started, but report the failed startup to the observer.
            val _ = Try(statusObserver.failed(projectionId, cause))
            cause
          }
          .via(killSwitch.flow)
          .viaMat(afterWrite)(Keep.right)
          .watchTermination { (nested, termination) =>
            // Once materialized, use the core completion that includes lifecycle callbacks.
            // Before materialization, use the actual stream outcome rather than the wrapper exception.
            nested.recover { case _: NeverMaterializedException => termination }(ExecutionContext.parasitic).flatten
          }
      case _ => super.mappedSource()
    }

  override def readPaused(): Future[Boolean] =
    offsetStore.readManagementState(projectionId).map(_.exists(_.paused))

  override def readOffsets(): Future[Option[Offset]] = offsetStore.readOffsets()

  override def saveOffset(projectionId: ProjectionId, offset: Offset): Future[Done] =
    offsetStore.saveOffset(projectionId, offset)

  def newRunningInstance(): RunningProjection =
    new TestRunningProjection(mappedSource(), killSwitch)

}

/**
 * INTERNAL API
 */
@InternalApi
private[projection] class TestRunningProjection(val source: Source[Done, ?], killSwitch: SharedKillSwitch)(
    implicit val system: ActorSystem[?])
    extends RunningProjection {

  protected val futureDone: Future[Done] = run()

  protected def run(): Future[Done] = source.run()

  override def stop(): Future[Done] = {
    killSwitch.shutdown()
    futureDone
  }
}
