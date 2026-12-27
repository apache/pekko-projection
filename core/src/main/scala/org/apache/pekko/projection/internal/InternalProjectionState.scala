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

package org.apache.pekko.projection.internal

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.FiniteDuration
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.typed.ActorSystem
import pekko.annotation.InternalApi
import pekko.event.LoggingAdapter
import pekko.projection.HandlerRecoveryStrategy
import pekko.projection.MergeableOffset
import pekko.projection.OffsetVerification.VerificationFailure
import pekko.projection.OffsetVerification.VerificationSuccess
import pekko.projection.ProjectionId
import pekko.projection.RunningProjection.AbortProjectionException
import pekko.projection.StatusObserver
import pekko.projection.scaladsl.Handler
import pekko.projection.scaladsl.HandlerLifecycle
import pekko.projection.scaladsl.MergeableOffsetSourceProvider
import pekko.projection.scaladsl.SourceProvider
import pekko.projection.scaladsl.VerifiableSourceProvider
import pekko.stream.KillSwitches
import pekko.stream.SharedKillSwitch
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Source

/**
 * INTERNAL API: an adapter that validates and loads a group before recovering its user handler, and owns its checkpoint.
 */
@InternalApi
private[projection] trait GroupedHandlerWithRecovery[Envelope] {
  def processWithRecovery(
      envelopes: Seq[Envelope],
      recoverAndPersist: (Option[(Envelope, () => Future[Done])], () => Future[Done]) => Future[Done],
      onCommitted: GroupedCheckpoint[Envelope] => Unit): Future[Done]
}

/**
 * INTERNAL API: an adapter that must know when the recovery strategy has skipped the envelope that it failed to process.
 */
@InternalApi
private[projection] trait HandlerWithSkip {

  /**
   * Called after the last attempt to process an envelope has failed, before the offset is saved.
   * Not called if the projection is stopping.
   */
  def skipped(): Unit
}

/**
 * INTERNAL API: checkpoint progress and the handled envelopes, paired with their original input positions in order.
 */
@InternalApi
private[projection] final case class GroupedCheckpoint[Envelope](
    lastStored: Envelope,
    storedCount: Int,
    foreachHandled: ((Int, Envelope) => Unit) => Unit)

/**
 * INTERNAL API
 */
@InternalApi
private[projection] abstract class InternalProjectionState[Offset, Envelope](
    projectionId: ProjectionId,
    sourceProvider: SourceProvider[Offset, Envelope],
    offsetStrategy: OffsetStrategy,
    handlerStrategy: HandlerStrategy,
    statusObserver: StatusObserver[Envelope],
    settings: ProjectionSettings) {

  def logger: LoggingAdapter
  implicit def system: ActorSystem[?]
  implicit def executionContext: ExecutionContext

  private var telemetry: Telemetry = NoopTelemetry
  private[projection] def getTelemetry() = telemetry

  def readPaused(): Future[Boolean]
  def readOffsets(): Future[Option[Offset]]
  def saveOffset(projectionId: ProjectionId, offset: Offset): Future[Done]
  val killSwitch: SharedKillSwitch = KillSwitches.shared(projectionId.id)
  val abort: Promise[Done] = Promise()

  protected def saveOffsetAndReport(
      projectionId: ProjectionId,
      projectionContext: ProjectionContextImpl[Offset, Envelope],
      batchSize: Int): Future[Done] = {
    saveOffset(projectionId, projectionContext.offset)
      .map { done =>
        try {
          statusObserver.offsetProgress(projectionId, projectionContext.envelope)
        } catch {
          case NonFatal(_) => // ignore
        }
        getTelemetry().onOffsetStored(batchSize)
        done
      }
  }

  protected def saveOffsetsAndReport(
      projectionId: ProjectionId,
      batch: Seq[ProjectionContextImpl[Offset, Envelope]]): Future[Done] = {

    // The batch contains multiple projections contexts. Each of these contexts may represent
    // a single envelope or a group of envelopes. The size of the batch and the size of the
    // group may differ.
    val totalNumberOfEnvelopes = batch.map { _.groupSize }.sum
    val last = batch.last

    saveOffsetAndReport(projectionId, last, totalNumberOfEnvelopes)
  }

  /**
   * A convenience method to serialize asynchronous operations to occur one after another is complete
   */
  private def serialize(batches: Map[String, Seq[ProjectionContextImpl[Offset, Envelope]]])(
      op: (String, Seq[ProjectionContextImpl[Offset, Envelope]]) => Future[Done]): Future[Done] = {

    val logProgressEvery: Int = 5
    val size = batches.size
    logger.debug("Processing [{}] partitioned batches serially", size)

    def loop(
        remaining: List[(String, Seq[ProjectionContextImpl[Offset, Envelope]])],
        n: Int): Future[Done] = {
      remaining match {
        case Nil                  => Future.successful(Done)
        case (key, batch) :: tail =>
          op(key, batch).flatMap { _ =>
            if (n % logProgressEvery == 0)
              logger.debug("Processed batches [{}] of [{}]", n, size)
            loop(tail, n + 1)
          }
      }
    }

    val result = loop(batches.toList, n = 1)

    result.onComplete {
      case Success(_) =>
        logger.debug("Processing completed of [{}] batches", size)
      case Failure(e) =>
        logger.error(e, "Processing of batches failed")
    }

    result

  }

  private def atLeastOnceProcessing(
      source: Source[ProjectionContextImpl[Offset, Envelope], NotUsed],
      afterEnvelopes: Int,
      orAfterDuration: FiniteDuration,
      recoveryStrategy: HandlerRecoveryStrategy): Source[Done, NotUsed] = {

    val atLeastOnceHandlerFlow
        : Flow[ProjectionContextImpl[Offset, Envelope], ProjectionContextImpl[Offset, Envelope], NotUsed] =
      handlerStrategy match {
        case single: SingleHandlerStrategy[Envelope @unchecked] =>
          val handler = single.handler()
          val handlerRecovery =
            HandlerRecoveryImpl[Offset, Envelope](projectionId, recoveryStrategy, logger, statusObserver, telemetry)
          val onSkip: () => Future[Done] = handler match {
            case h: HandlerWithSkip =>
              () =>
                // when stopped during a retry the envelope has not been skipped, and its offset must not be saved
                if (abort.isCompleted) abort.future
                else {
                  h.skipped()
                  Future.successful(Done)
                }
            case _ => () => Future.successful(Done)
          }

          Flow[ProjectionContextImpl[Offset, Envelope]].mapAsync(parallelism = 1) { context =>
            val measured: () => Future[Done] = { () =>
              handler.process(context.envelope).map { done =>
                statusObserver.afterProcess(projectionId, context.envelope)
                // `telemetry.afterProcess` is invoked immediately after `handler.process`
                telemetry.afterProcess(context.externalContext)
                done
              }
            }
            handlerRecovery
              .applyRecovery(context.envelope, context.offset, context.offset, abort.future, measured, onSkip)
              .map { _ =>
                context
              }

          }

        case grouped: GroupedHandlerStrategy[Envelope @unchecked] =>
          val groupAfterEnvelopes = grouped.afterEnvelopes.getOrElse(settings.groupAfterEnvelopes)
          val groupAfterDuration = grouped.orAfterDuration.getOrElse(settings.groupAfterDuration)
          val handler = grouped.handler()
          val handlerRecovery =
            HandlerRecoveryImpl[Offset, Envelope](projectionId, recoveryStrategy, logger, statusObserver, telemetry)

          Flow[ProjectionContextImpl[Offset, Envelope]]
            .groupedWithin(groupAfterEnvelopes, groupAfterDuration)
            .filterNot(_.isEmpty)
            .mapAsync(parallelism = 1) { group =>
              val first = group.head
              val last = group.last
              val envelopes = group.map { _.envelope }
              val measured: () => Future[Done] = { () =>
                handler.process(envelopes).map { done =>
                  group.foreach { ctx =>
                    statusObserver.afterProcess(projectionId, ctx.envelope)
                    telemetry.afterProcess(ctx.externalContext)
                  }
                  done
                }
              }
              handlerRecovery
                .applyRecovery(first.envelope, first.offset, last.offset, abort.future, measured)
                .map { _ =>
                  last.copy(groupSize = envelopes.length)
                }
            }

        case f: FlowHandlerStrategy[Envelope @unchecked] =>
          val flow =
            f.flowCtx.asFlow.watchTermination {
              case (_, futDone) =>
                futDone.recoverWith {
                  case t =>
                    telemetry.error(t)
                    futDone
                }
            }
          Flow[ProjectionContextImpl[Offset, Envelope]]
            .map { context => context.envelope -> context }
            .via(flow)
            .map {
              case (_, context) =>
                val ctx = context.asInstanceOf[ProjectionContextImpl[Offset, Envelope]]
                statusObserver.afterProcess(projectionId, ctx.envelope)
                telemetry.afterProcess(ctx.externalContext)
                ctx
            }
      }

    if (afterEnvelopes == 1)
      // optimization of general AtLeastOnce case
      source.via(atLeastOnceHandlerFlow).mapAsync(1) { context =>
        saveOffsetAndReport(projectionId, context, context.groupSize)
      }
    else {
      source
        .via(atLeastOnceHandlerFlow)
        .groupedWithin(afterEnvelopes, orAfterDuration)
        .filterNot(_.isEmpty)
        .mapAsync(parallelism = 1) { batch =>
          saveOffsetsAndReport(projectionId, batch)
        }
    }
  }

  /**
   * ExactlyOnce or async store of offset by the handler adapter.
   */
  private def offsetStoredByHandlerProcessing(
      source: Source[ProjectionContextImpl[Offset, Envelope], NotUsed],
      recoveryStrategy: HandlerRecoveryStrategy): Source[Done, NotUsed] = {

    val handlerRecovery =
      HandlerRecoveryImpl[Offset, Envelope](projectionId, recoveryStrategy, logger, statusObserver, telemetry)

    def reportOffsetProgress(envelope: Envelope, groupSize: Int): Unit = {
      try {
        statusObserver.offsetProgress(projectionId, envelope)
      } catch {
        case NonFatal(_) => // ignore
      }
      telemetry.onOffsetStored(groupSize)
    }

    def processGrouped(
        handler: Handler[Seq[Envelope]],
        handlerRecovery: HandlerRecoveryImpl[Offset, Envelope],
        envelopesAndOffsets: Seq[ProjectionContextImpl[Offset, Envelope]]): Future[Done] = {

      def processEnvelopes(partitioned: Seq[ProjectionContextImpl[Offset, Envelope]]): Future[Done] = {
        val first = partitioned.head
        val firstOffset = first.offset
        val lastOffset = partitioned.last.offset
        val envelopes = partitioned.map {
          _.envelope
        }

        def reportProcessed(): Unit =
          partitioned.foreach { ctx =>
            statusObserver.afterProcess(projectionId, ctx.envelope)
            telemetry.afterProcess(ctx.externalContext)
          }

        handler match {
          // A buffered group can reach mapAsync after the earlier group drains on stop.
          case _: GroupedHandlerWithRecovery[?] if abort.isCompleted =>
            abort.future

          case owned: GroupedHandlerWithRecovery[Envelope @unchecked] =>
            // One decision per partitioned group, never shared between runs or retrying groups.
            var skipped = false
            val recoverAndPersist =
              (userWork: Option[(Envelope, () => Future[Done])], persist: () => Future[Done]) =>
                userWork match {
                  case None =>
                    if (abort.isCompleted) abort.future else persist()
                  case Some((representative, invoke)) =>
                    val onSkip = () => {
                      if (abort.isCompleted) abort.future
                      else {
                        skipped = true
                        persist()
                      }
                    }
                    // Attribute error callbacks to an envelope from the user group. The logged range is the source batch.
                    val recovered =
                      handlerRecovery.applyRecovery(
                        representative,
                        firstOffset,
                        lastOffset,
                        abort.future,
                        invoke,
                        onSkip)

                    // A successful skip already stored the checkpoint. A failed write is not a user-handler failure and
                    // must not be retried against possibly advanced in-memory state.
                    recovered.flatMap { _ =>
                      if (skipped) recovered else persist()
                    }
                }
            val onCommitted = (checkpoint: GroupedCheckpoint[Envelope]) => {
              if (!skipped) {
                // Use original input slots for telemetry, but the loaded envelope that was delivered to the user.
                val contexts = partitioned.iterator
                var nextIndex = 0
                checkpoint.foreachHandled { (inputIndex, loaded) =>
                  while (nextIndex < inputIndex) {
                    val _ = contexts.next()
                    nextIndex += 1
                  }
                  val context = contexts.next()
                  nextIndex += 1
                  statusObserver.afterProcess(projectionId, loaded)
                  telemetry.afterProcess(context.externalContext)
                }
              }
              reportOffsetProgress(checkpoint.lastStored, checkpoint.storedCount)
            }
            owned.processWithRecovery(envelopes, recoverAndPersist, onCommitted)

          case _ =>
            val measured = () =>
              handler.process(envelopes).map { done =>
                reportProcessed()
                done
              }
            val onSkip = () =>
              handler match {
                case h: HandlerWithSkip =>
                  // when stopped during a retry the group has not been skipped, and its offsets must not be saved
                  if (abort.isCompleted) abort.future
                  else {
                    h.skipped()
                    saveOffsetsAndReport(projectionId, partitioned)
                  }
                case _ => saveOffsetsAndReport(projectionId, partitioned)
              }
            handlerRecovery.applyRecovery(first.envelope, firstOffset, lastOffset, abort.future, measured, onSkip)
        }
      }

      sourceProvider match {
        case _: MergeableOffsetSourceProvider[?, ?] =>
          val batches = envelopesAndOffsets
            .flatMap {
              case context @ ProjectionContextImpl(offset: MergeableOffset[?] @unchecked, _, _, _) =>
                offset.entries.toSeq.map {
                  case (key, _) => (key, context)
                }
              case _ =>
                // should never happen
                throw new IllegalStateException("The offset should always be of type MergeableOffset")
            }
            .groupBy { case (key, _) => key }
            .map {
              case (key, keyAndContexts) =>
                val envs = keyAndContexts.map {
                  case (_, context) => context.asInstanceOf[ProjectionContextImpl[Offset, Envelope]]
                }
                key -> envs
            }

          // process batches in sequence, but not concurrently, in order to provide singled threaded guarantees
          // to the user envelope handler
          serialize(batches) {
            case (surrogateKey, partitionedEnvelopes) =>
              logger.debug("Processing grouped envelopes for MergeableOffset with key [{}]", surrogateKey)
              processEnvelopes(partitionedEnvelopes)
          }
        case _ =>
          processEnvelopes(envelopesAndOffsets)
      }
    }

    handlerStrategy match {
      case single: SingleHandlerStrategy[Envelope @unchecked] =>
        val handler: Handler[Envelope] = single.handler()
        source
          .mapAsync(1) { context =>
            val measured: () => Future[Done] = () => {
              handler.process(context.envelope).map { done =>
                statusObserver.afterProcess(projectionId, context.envelope)
                // `telemetry.afterProcess` is invoked immediately after `handler.process`
                telemetry.afterProcess(context.externalContext)

                try {
                  statusObserver.offsetProgress(projectionId, context.envelope)
                } catch {
                  case NonFatal(_) => // ignore
                }
                telemetry.onOffsetStored(1)

                done
              }
            }

            val onSkip = () =>
              handler match {
                case h: HandlerWithSkip =>
                  // when stopped during a retry the envelope has not been skipped, and its offset must not be saved
                  if (abort.isCompleted) abort.future
                  else {
                    h.skipped()
                    saveOffsetAndReport(projectionId, context, 1)
                  }
                case _ => saveOffsetAndReport(projectionId, context, 1)
              }
            handlerRecovery.applyRecovery(
              context.envelope,
              context.offset,
              context.offset,
              abort.future,
              measured,
              onSkip)

          }

      case grouped: GroupedHandlerStrategy[Envelope @unchecked] =>
        val groupAfterEnvelopes = grouped.afterEnvelopes.getOrElse(settings.groupAfterEnvelopes)
        val groupAfterDuration = grouped.orAfterDuration.getOrElse(settings.groupAfterDuration)
        val handler = grouped.handler()
        val reportsStoredGroup = handler.isInstanceOf[GroupedHandlerWithRecovery[?]]

        source
          .groupedWithin(groupAfterEnvelopes, groupAfterDuration)
          .filterNot(_.isEmpty)
          .mapAsync(parallelism = 1) { group =>
            val processed = processGrouped(handler, handlerRecovery, group)
            if (reportsStoredGroup) processed
            else
              processed.map { done =>
                reportOffsetProgress(group.last.envelope, group.length)
                done
              }
          }

      case _: FlowHandlerStrategy[?] =>
        // not possible, no API for this
        throw new IllegalStateException("Unsupported combination of exactlyOnce and flow")
    }
  }

  private def atMostOnceProcessing(
      source: Source[ProjectionContextImpl[Offset, Envelope], NotUsed],
      recoveryStrategy: HandlerRecoveryStrategy): Source[Done, NotUsed] = {

    val handlerRecovery =
      HandlerRecoveryImpl[Offset, Envelope](projectionId, recoveryStrategy, logger, statusObserver, telemetry)

    handlerStrategy match {
      case single: SingleHandlerStrategy[Envelope @unchecked] =>
        val handler = single.handler()
        source
          .mapAsync(parallelism = 1) { context =>
            saveOffsetAndReport(projectionId, context, 1).flatMap { _ =>
              val measured: () => Future[Done] = { () =>
                handler.process(context.envelope).map { done =>
                  statusObserver.afterProcess(projectionId, context.envelope)
                  // `telemetry.afterProcess` is invoked immediately after `handler.process`
                  telemetry.afterProcess(context.externalContext)
                  done
                }
              }

              handlerRecovery
                .applyRecovery(context.envelope, context.offset, context.offset, abort.future, measured)
            }
          }
          .map(_ => Done)
      case _ =>
        // not possible, no API for this
        throw new IllegalStateException("Unsupported combination of atMostOnce and grouped")
    }

  }

  def mappedSource(): Source[Done, Future[Done]] = {
    val handlerLifecycle = handlerStrategy.lifecycle
    statusObserver.started(projectionId)
    telemetry = TelemetryProvider.start(projectionId, system)

    val source: Source[ProjectionContextImpl[Offset, Envelope], NotUsed] =
      Source
        .futureSource(readPaused().flatMap {
          case false =>
            logger.debug("Projection [{}] started in resumed mode.", projectionId)
            handlerLifecycle
              .tryStart()
              .flatMap { _ =>
                sourceProvider
                  .source(() => readOffsets())
              }
          case true =>
            logger.info("Projection [{}] started in paused mode.", projectionId)
            // paused stream, no elements
            Future.successful(Source.never[Envelope])
        })
        .via(killSwitch.flow)
        .map { env =>
          statusObserver.beforeProcess(projectionId, env)
          val externalContext = telemetry.beforeProcess(env, sourceProvider.extractCreationTime(env))
          ProjectionContextImpl(sourceProvider.extractOffset(env), env, externalContext)
        }
        .filter { context =>
          sourceProvider match {
            case vsp: VerifiableSourceProvider[Offset, Envelope] =>
              vsp.verifyOffset(context.offset) match {
                case VerificationSuccess         => true
                case VerificationFailure(reason) =>
                  logger.warning(
                    "Source provider instructed projection to skip offset [{}] with reason: {}",
                    context.offset,
                    reason)
                  false
              }
            case _ => true
          }
        }
        .mapMaterializedValue(_ => NotUsed)

    val composedSource: Source[Done, NotUsed] =
      offsetStrategy match {
        case ExactlyOnce(recoveryStrategyOpt) =>
          offsetStoredByHandlerProcessing(source, recoveryStrategyOpt.getOrElse(settings.recoveryStrategy))

        case OffsetStoredByHandler(recoveryStrategyOpt) =>
          offsetStoredByHandlerProcessing(source, recoveryStrategyOpt.getOrElse(settings.recoveryStrategy))

        case AtLeastOnce(afterEnvelopesOpt, orAfterDurationOpt, recoveryStrategyOpt) =>
          atLeastOnceProcessing(
            source,
            afterEnvelopesOpt.getOrElse(settings.saveOffsetAfterEnvelopes),
            orAfterDurationOpt.getOrElse(settings.saveOffsetAfterDuration),
            recoveryStrategyOpt.getOrElse(settings.recoveryStrategy))

        case AtMostOnce(recoveryStrategyOpt) =>
          atMostOnceProcessing(source, recoveryStrategyOpt.getOrElse(settings.recoveryStrategy))
      }

    stopHandlerOnTermination(composedSource, handlerLifecycle)

  }

  /**
   * Adds a `watchTermination` on the passed Source that will call the `stopHandler` on completion.
   *
   * The stopHandler function is called on success or failure. In case of failure, the original failure is preserved.
   */
  private def stopHandlerOnTermination(
      src: Source[Done, NotUsed],
      handlerLifecycle: HandlerLifecycle): Source[Done, Future[Done]] = {
    src
      .watchTermination { (_, futDone) =>
        handlerStrategy.recreateHandlerOnNextAccess()
        futDone
          .andThen { case _ => handlerLifecycle.tryStop() }
          .andThen {
            case Success(_) =>
              telemetry.stopped()
              statusObserver.stopped(projectionId)
            case Failure(AbortProjectionException) =>
              telemetry.stopped()
              statusObserver.stopped(projectionId) // no restart
            case Failure(exc) =>
              // For observer and telemetry, invoke failed first and stopped second.
              Try(telemetry.failed(exc))
              Try(telemetry.stopped())
              Try(statusObserver.failed(projectionId, exc))
              Try(statusObserver.stopped(projectionId))
          }
      }
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private[projection] final case class ManagementState(paused: Boolean)
