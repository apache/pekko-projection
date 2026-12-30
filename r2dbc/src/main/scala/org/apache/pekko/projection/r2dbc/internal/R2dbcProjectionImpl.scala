/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2022 - 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.projection.r2dbc.internal

import java.util.concurrent.atomic.AtomicLong

import scala.annotation.nowarn
import scala.collection.immutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

import io.r2dbc.spi.ConnectionFactory

import org.apache.pekko
import pekko.Done
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.annotation.InternalApi
import pekko.event.Logging
import pekko.event.LoggingAdapter
import pekko.persistence.query.DeletedDurableState
import pekko.persistence.query.UpdatedDurableState
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.LoadEventQuery
import pekko.persistence.r2dbc.ConnectionFactoryProvider
import pekko.persistence.r2dbc.ConnectionFactorySettings
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.internal.R2dbcExecutor
import pekko.persistence.state.scaladsl.DurableStateStore
import pekko.persistence.state.scaladsl.GetObjectResult
import pekko.projection.BySlicesSourceProvider
import pekko.projection.HandlerRecoveryStrategy
import pekko.projection.ProjectionContext
import pekko.projection.ProjectionId
import pekko.projection.RunningProjection
import pekko.projection.RunningProjection.AbortProjectionException
import pekko.projection.RunningProjectionManagement
import pekko.projection.StatusObserver
import pekko.projection.internal.ActorHandlerInit
import pekko.projection.internal.AtLeastOnce
import pekko.projection.internal.AtMostOnce
import pekko.projection.internal.CanTriggerReplay
import pekko.projection.internal.ExactlyOnce
import pekko.projection.internal.GroupedCheckpoint
import pekko.projection.internal.GroupedHandlerStrategy
import pekko.projection.internal.GroupedHandlerWithRecovery
import pekko.projection.internal.HandlerStrategy
import pekko.projection.internal.HandlerWithSkip
import pekko.projection.internal.InternalProjection
import pekko.projection.internal.InternalProjectionState
import pekko.projection.internal.ManagementState
import pekko.projection.internal.OffsetStoredByHandler
import pekko.projection.internal.OffsetStrategy
import pekko.projection.internal.ProjectionContextImpl
import pekko.projection.internal.ProjectionSettings
import pekko.projection.internal.SettingsImpl
import pekko.projection.javadsl
import pekko.projection.r2dbc.R2dbcProjectionSettings
import pekko.projection.r2dbc.internal.R2dbcOffsetStore.RejectedEnvelope
import pekko.projection.r2dbc.internal.R2dbcProjectionImpl.extractOffsetPidSeqNr
import pekko.projection.r2dbc.internal.h2.H2OffsetStoreTables
import pekko.projection.r2dbc.scaladsl.R2dbcHandler
import pekko.projection.r2dbc.scaladsl.R2dbcSession
import pekko.projection.scaladsl
import pekko.projection.scaladsl.Handler
import pekko.projection.scaladsl.SourceProvider
import pekko.stream.RestartSettings
import pekko.stream.scaladsl.FlowWithContext
import pekko.stream.scaladsl.Source

import org.slf4j.Logger
import org.slf4j.LoggerFactory

import com.typesafe.config.Config

/**
 * INTERNAL API
 */
@InternalApi
private[projection] object R2dbcProjectionImpl {
  import pekko.persistence.r2dbc.internal.EnvelopeOrigin.fromBacktracking
  import pekko.persistence.r2dbc.internal.EnvelopeOrigin.isFilteredEvent

  val log: Logger = LoggerFactory.getLogger(classOf[R2dbcProjectionImpl[?, ?]])

  private val FutureDone: Future[Done] = Future.successful(Done)

  private[projection] def createOffsetStore(
      projectionId: ProjectionId,
      sourceProvider: Option[BySlicesSourceProvider],
      settings: R2dbcProjectionSettings,
      r2dbcExecutor: R2dbcExecutor,
      databaseExecutionContext: ExecutionContext)(implicit system: ActorSystem[?]): R2dbcOffsetStore =
    R2dbcOffsetStore.fromConfig(projectionId, sourceProvider, system, settings, r2dbcExecutor)(databaseExecutionContext)

  /**
   * The connection factory of `settings.useConnectionFactory`. With the H2 dialect it creates the offset store
   * tables before the first connection is handed out, since there is no schema script for an in-process database.
   */
  private[projection] def connectionFactory(settings: R2dbcProjectionSettings, config: Config)(
      implicit system: ActorSystem[?]): ConnectionFactory = {
    val connectionFactory =
      ConnectionFactoryProvider(system).connectionFactoryFor(settings.useConnectionFactory, config)
    settings.dialect match {
      case Dialect.H2 =>
        H2OffsetStoreTables.creatingTables(connectionFactory, connectionFactoryConfig(settings, config), settings)
      case _ => connectionFactory
    }
  }

  /**
   * Where the database calls of `settings.useConnectionFactory` run. That is the `h2.use-dispatcher` of the connection
   * factory for the H2 driver, because it blocks. Selected by the driver and not by `settings.dialect`, because
   * `R2dbcSession.withSession` can be used with a connection factory of another database than the projections.
   */
  private[projection] def databaseExecutionContext(settings: R2dbcProjectionSettings, config: Config)(
      implicit system: ActorSystem[?]): ExecutionContext = {
    val cfConfig = connectionFactoryConfig(settings, config)
    if (cfConfig.getString("driver") == "h2") H2OffsetStoreTables.executionContext(system, cfConfig)
    else system.executionContext
  }

  /**
   * The executor runs the database calls on the [[databaseExecutionContext]].
   */
  private[projection] def createR2dbcExecutor(
      connectionFactory: ConnectionFactory,
      settings: R2dbcProjectionSettings,
      config: Config,
      logger: Logger = log)(implicit system: ActorSystem[?]): R2dbcExecutor =
    new R2dbcExecutor(
      connectionFactory,
      logger,
      settings.logDbCallsExceeding,
      ConnectionFactorySettings.closeCallsExceeding(connectionFactoryConfig(settings, config)))(
      databaseExecutionContext(settings, config),
      system)

  private def connectionFactoryConfig(settings: R2dbcProjectionSettings, config: Config)(
      implicit system: ActorSystem[?]): Config =
    config.withFallback(system.settings.config).getConfig(settings.useConnectionFactory)

  private val loadEnvelopeCounter = new AtomicLong

  def loadEnvelope[Envelope](env: Envelope, sourceProvider: SourceProvider[?, Envelope])(
      implicit
      ec: ExecutionContext): Future[Envelope] = {
    env match {
      case eventEnvelope: EventEnvelope[?]
          if fromBacktracking(eventEnvelope) && eventEnvelope.eventOption.isEmpty && !eventEnvelope.filtered =>
        val pid = eventEnvelope.persistenceId
        val seqNr = eventEnvelope.sequenceNr
        (sourceProvider match {
          case loadEventQuery: LoadEventQuery =>
            loadEventQuery.loadEnvelope[Any](pid, seqNr)
          case loadEventQuery: pekko.persistence.query.typed.javadsl.LoadEventQuery =>
            import scala.jdk.FutureConverters._
            loadEventQuery.loadEnvelope[Any](pid, seqNr).asScala
          case _ =>
            throw new IllegalArgumentException(
              s"Expected sourceProvider [${sourceProvider.getClass.getName}] " +
              "to implement LoadEventQuery when used with eventsBySlices.")
        }).map { loadedEnv =>
          val count = loadEnvelopeCounter.incrementAndGet()
          if (count % 1000 == 0)
            log.infoN("Loaded event lazily, persistenceId [{}], seqNr [{}]. Load count [{}]", pid, seqNr, count)
          else
            log.debugN("Loaded event lazily, persistenceId [{}], seqNr [{}]. Load count [{}]", pid, seqNr, count)
          loadedEnv.asInstanceOf[Envelope]
        }

      case upd: UpdatedDurableState[?] if upd.value == null =>
        val pid = upd.persistenceId
        (sourceProvider match {
          case store: DurableStateStore[?] =>
            store.getObject(pid)
          case store: pekko.persistence.state.javadsl.DurableStateStore[?] =>
            import scala.jdk.FutureConverters._
            store.getObject(pid).asScala.map(_.toScala)
          case unknown =>
            throw new IllegalArgumentException(s"Unsupported source provider type '${unknown.getClass}'")
        }).map {
          case GetObjectResult(Some(loadedValue), loadedRevision) =>
            val count = loadEnvelopeCounter.incrementAndGet()
            if (count % 1000 == 0)
              log.infoN(
                "Loaded durable state lazily, persistenceId [{}], revision [{}]. Load count [{}]",
                pid,
                loadedRevision,
                count)
            else
              log.debugN(
                "Loaded durable state lazily, persistenceId [{}], revision [{}]. Load count [{}]",
                pid,
                loadedRevision,
                count)
            new UpdatedDurableState(pid, loadedRevision, loadedValue, upd.offset, upd.timestamp)
              .asInstanceOf[Envelope]
          case GetObjectResult(None, loadedRevision) =>
            new DeletedDurableState(pid, loadedRevision, upd.offset, upd.timestamp)
              .asInstanceOf[Envelope]
        }

      case _ =>
        Future.successful(env)
    }
  }

  private def extractOffsetPidSeqNr[Offset, Envelope](
      sourceProvider: SourceProvider[Offset, Envelope],
      envelope: Envelope): OffsetPidSeqNr =
    extractOffsetPidSeqNr(sourceProvider.extractOffset(envelope), envelope)

  private def extractOffsetPidSeqNr[Offset, Envelope](offset: Offset, envelope: Envelope): OffsetPidSeqNr = {
    // we could define a new trait for the SourceProvider to implement this in case other (custom) envelope types are needed
    envelope match {
      case env: EventEnvelope[?]       => OffsetPidSeqNr(offset, env.persistenceId, env.sequenceNr)
      case chg: UpdatedDurableState[?] => OffsetPidSeqNr(offset, chg.persistenceId, chg.revision)
      case del: DeletedDurableState[?] => OffsetPidSeqNr(offset, del.persistenceId, del.revision)
      case _                           => OffsetPidSeqNr(offset)
    }
  }

  private[projection] def adaptedHandlerForExactlyOnce[Offset, Envelope](
      sourceProvider: SourceProvider[Offset, Envelope],
      handlerFactory: () => R2dbcHandler[Envelope],
      offsetStore: R2dbcOffsetStore,
      r2dbcExecutor: R2dbcExecutor)(implicit ec: ExecutionContext, system: ActorSystem[?]): () => Handler[Envelope] = {
    () =>
      new AdaptedR2dbcHandler(handlerFactory()) with InflightWhenSkipped[Envelope] {
        override protected def inflightOffsetStore: R2dbcOffsetStore = offsetStore

        override def process(envelope: Envelope): Future[Done] = {
          clearFailed()
          import R2dbcOffsetStore.Validation._
          offsetStore
            .validate(envelope)
            .flatMap {
              case Accepted =>
                if (isFilteredEvent(envelope)) {
                  val offset = extractOffsetPidSeqNr(sourceProvider, envelope)
                  offsetStore.saveOffset(offset)
                } else {
                  loadEnvelope(envelope, sourceProvider).flatMap { loadedEnvelope =>
                    val offset = extractOffsetPidSeqNr(sourceProvider, loadedEnvelope)
                    trackFailed(loadedEnvelope :: Nil) {
                      r2dbcExecutor.withConnection("exactly-once handler") { conn =>
                        // run users handler
                        val session = new R2dbcSession(conn)
                        delegate
                          .process(session, loadedEnvelope)
                          .flatMap { _ =>
                            offsetStore.saveOffsetInTx(conn, offset)
                          }
                      }
                    }
                  }
                }
              case Duplicate =>
                FutureDone
              case RejectedSeqNr =>
                triggerReplayIfPossible(sourceProvider, offsetStore, envelope)
                FutureDone
              case RejectedBacktrackingSeqNr =>
                if (triggerReplayIfPossible(sourceProvider, offsetStore, envelope))
                  FutureDone
                else
                  throwRejectedEnvelope(sourceProvider, envelope)
            }
        }
      }
  }

  private[projection] def adaptedHandlerForGrouped[Offset, Envelope](
      sourceProvider: SourceProvider[Offset, Envelope],
      handlerFactory: () => R2dbcHandler[Seq[Envelope]],
      offsetStore: R2dbcOffsetStore,
      r2dbcExecutor: R2dbcExecutor)(
      implicit
      ec: ExecutionContext,
      system: ActorSystem[?]): () => Handler[Seq[Envelope]] = { () =>
    new AdaptedR2dbcHandler(handlerFactory()) with InflightWhenSkipped[Envelope] {
      override protected def inflightOffsetStore: R2dbcOffsetStore = offsetStore

      override def process(envelopes: Seq[Envelope]): Future[Done] = {
        clearFailed()
        import R2dbcOffsetStore.Validation._
        offsetStore.validateAll(envelopes).flatMap { isAcceptedEnvelopes =>
          val acceptedEnvelopes = isAcceptedEnvelopes.collect {
            case (env, Accepted) => env
          }

          // A rejected envelope from backtracking, without replay support, fails the whole group. That is done after
          // the accepted envelopes of the group have been handled and their offsets stored. Otherwise a gap that is
          // never filled would also lose the accepted envelopes of every later group with an envelope of that
          // persistence id.
          val notReplayed = isAcceptedEnvelopes.flatMap {
            case (env, RejectedSeqNr) =>
              triggerReplayIfPossible(sourceProvider, offsetStore, env)
              None
            case (env, RejectedBacktrackingSeqNr) =>
              if (triggerReplayIfPossible(sourceProvider, offsetStore, env)) None
              else Some(env)
            case _ =>
              None
          }

          val processAccepted =
            if (acceptedEnvelopes.isEmpty) {
              FutureDone
            } else {
              // All accepted envelopes of the group, also the filtered events that are not seen by the handler. They are
              // tracked before they are loaded, so that their offsets are stored when the group is skipped because one
              // of them could not be loaded.
              trackFailed(acceptedEnvelopes) {
                Future.sequence(acceptedEnvelopes.map(env => loadEnvelope(env, sourceProvider))).flatMap {
                  loadedEnvelopes =>
                    val offsets = loadedEnvelopes.iterator.map(extractOffsetPidSeqNr(sourceProvider, _)).toVector
                    val filteredEnvelopes = loadedEnvelopes.filterNot(isFilteredEvent)
                    if (filteredEnvelopes.isEmpty) {
                      offsetStore.saveOffsets(offsets)
                    } else {
                      r2dbcExecutor.withConnection("grouped handler") { conn =>
                        // run users handler
                        val session = new R2dbcSession(conn)
                        delegate.process(session, filteredEnvelopes).flatMap { _ =>
                          offsetStore.saveOffsetsInTx(conn, offsets)
                        }
                      }
                    }
                }
              }
            }

          notReplayed.headOption match {
            case Some(env) => processAccepted.map(_ => throwRejectedEnvelope(sourceProvider, env))
            case None      => processAccepted
          }
        }
      }
    }
  }

  private[projection] def adaptedHandlerForAtLeastOnce[Offset, Envelope](
      sourceProvider: SourceProvider[Offset, Envelope],
      handlerFactory: () => R2dbcHandler[Envelope],
      offsetStore: R2dbcOffsetStore,
      r2dbcExecutor: R2dbcExecutor)(implicit ec: ExecutionContext, system: ActorSystem[?]): () => Handler[Envelope] = {
    () =>
      new AdaptedR2dbcHandler(handlerFactory()) with InflightWhenSkipped[Envelope] {
        override protected def inflightOffsetStore: R2dbcOffsetStore = offsetStore

        override def process(envelope: Envelope): Future[Done] = {
          clearFailed()
          import R2dbcOffsetStore.Validation._
          offsetStore
            .validate(envelope)
            .flatMap {
              case Accepted =>
                if (isFilteredEvent(envelope)) {
                  offsetStore.addInflight(envelope)
                  FutureDone
                } else {
                  loadEnvelope(envelope, sourceProvider).flatMap { loadedEnvelope =>
                    trackFailed(loadedEnvelope :: Nil) {
                      r2dbcExecutor
                        .withConnection("at-least-once handler") { conn =>
                          // run users handler
                          val session = new R2dbcSession(conn)
                          delegate.process(session, loadedEnvelope)
                        }
                    }
                      .map { _ =>
                        offsetStore.addInflight(loadedEnvelope)
                        Done
                      }
                  }
                }
              case Duplicate =>
                FutureDone
              case RejectedSeqNr =>
                triggerReplayIfPossible(sourceProvider, offsetStore, envelope)
                FutureDone
              case RejectedBacktrackingSeqNr =>
                if (triggerReplayIfPossible(sourceProvider, offsetStore, envelope))
                  FutureDone
                else
                  throwRejectedEnvelope(sourceProvider, envelope)
            }
        }
      }
  }

  private[projection] def adaptedHandlerForAtLeastOnceAsync[Offset, Envelope](
      sourceProvider: SourceProvider[Offset, Envelope],
      handlerFactory: () => Handler[Envelope],
      offsetStore: R2dbcOffsetStore)(implicit ec: ExecutionContext, system: ActorSystem[?]): () => Handler[Envelope] = {
    () =>
      new AdaptedHandler(handlerFactory()) with InflightWhenSkipped[Envelope] {
        override protected def inflightOffsetStore: R2dbcOffsetStore = offsetStore

        override def process(envelope: Envelope): Future[Done] = {
          clearFailed()
          import R2dbcOffsetStore.Validation._
          offsetStore
            .validate(envelope)
            .flatMap {
              case Accepted =>
                if (isFilteredEvent(envelope)) {
                  offsetStore.addInflight(envelope)
                  FutureDone
                } else {
                  loadEnvelope(envelope, sourceProvider).flatMap { loadedEnvelope =>
                    trackFailed(loadedEnvelope :: Nil)(delegate.process(loadedEnvelope))
                      .map { _ =>
                        offsetStore.addInflight(loadedEnvelope)
                        Done
                      }
                  }
                }
              case Duplicate =>
                FutureDone
              case RejectedSeqNr =>
                triggerReplayIfPossible(sourceProvider, offsetStore, envelope)
                FutureDone
              case RejectedBacktrackingSeqNr =>
                if (triggerReplayIfPossible(sourceProvider, offsetStore, envelope))
                  FutureDone
                else
                  throwRejectedEnvelope(sourceProvider, envelope)
            }
        }
      }
  }

  private[projection] def adaptedHandlerForGroupedAsync[Offset, Envelope](
      sourceProvider: SourceProvider[Offset, Envelope],
      handlerFactory: () => Handler[Seq[Envelope]],
      offsetStore: R2dbcOffsetStore)(
      implicit
      ec: ExecutionContext,
      system: ActorSystem[?]): () => Handler[Seq[Envelope]] = { () =>
    new AdaptedHandler(handlerFactory()) with GroupedHandlerWithRecovery[Envelope] {
      override def process(envelopes: Seq[Envelope]): Future[Done] =
        processWithRecovery(
          envelopes,
          (userWork, persist) => userWork.fold(persist()) { case (_, invoke) => invoke().flatMap(_ => persist()) },
          _ => ())

      override def processWithRecovery(
          envelopes: Seq[Envelope],
          recoverAndPersist: (Option[(Envelope, () => Future[Done])], () => Future[Done]) => Future[Done],
          onCommitted: GroupedCheckpoint[Envelope] => Unit): Future[Done] = {
        import R2dbcOffsetStore.Validation._
        offsetStore.validateAll(envelopes).flatMap { isAcceptedEnvelopes =>
          isAcceptedEnvelopes.foreach {
            case (env, RejectedSeqNr) =>
              triggerReplayIfPossible(sourceProvider, offsetStore, env)
            case (env, RejectedBacktrackingSeqNr) =>
              if (triggerReplayIfPossible(sourceProvider, offsetStore, env))
                FutureDone
              else
                throwRejectedEnvelope(sourceProvider, env)
            case _ =>
          }

          val acceptedEnvelopes = isAcceptedEnvelopes.collect {
            case (env, Accepted) => env
          }

          if (acceptedEnvelopes.isEmpty) {
            FutureDone
          } else {
            Future.sequence(acceptedEnvelopes.map(env => loadEnvelope(env, sourceProvider))).flatMap {
              loadedEnvelopes =>
                val offsets = loadedEnvelopes.iterator.map(extractOffsetPidSeqNr(sourceProvider, _)).toVector
                val handledEnvelopes = loadedEnvelopes.filterNot(isFilteredEvent)
                val userWork =
                  if (handledEnvelopes.isEmpty) None
                  else Some(handledEnvelopes.head -> (() => delegate.process(handledEnvelopes)))
                val saved = recoverAndPersist(userWork, () => offsetStore.saveOffsets(offsets))

                saved.map { done =>
                  val foreachHandled = (report: (Int, Envelope) => Unit) => {
                    if (handledEnvelopes.nonEmpty) {
                      val accepted = loadedEnvelopes.iterator
                      val inputs = isAcceptedEnvelopes.iterator
                      var inputIndex = 0
                      while (inputs.hasNext) {
                        if (inputs.next()._2 == Accepted) {
                          val loaded = accepted.next()
                          if (!isFilteredEvent(loaded)) report(inputIndex, loaded)
                        }
                        inputIndex += 1
                      }
                    }
                  }
                  onCommitted(GroupedCheckpoint(loadedEnvelopes.last, loadedEnvelopes.size, foreachHandled))
                  done
                }
            }
          }
        }
      }
    }
  }

  private[projection] def adaptedHandlerForFlow[Offset, Envelope](
      sourceProvider: SourceProvider[Offset, Envelope],
      handler: FlowWithContext[Envelope, ProjectionContext, Done, ProjectionContext, ?],
      offsetStore: R2dbcOffsetStore,
      settings: R2dbcProjectionSettings)(
      implicit system: ActorSystem[?]): FlowWithContext[Envelope, ProjectionContext, Done, ProjectionContext, ?] = {
    import R2dbcOffsetStore.Validation._
    implicit val ec: ExecutionContext = system.executionContext
    FlowWithContext[Envelope, ProjectionContext]
      .mapAsync(1) { env =>
        offsetStore
          .validate(env)
          .flatMap {
            case Accepted =>
              if (isFilteredEvent(env) && settings.warnAboutFilteredEventsInFlow) {
                log.info("atLeastOnceFlow doesn't support of skipping envelopes. Envelope [{}] still emitted.", env)
              }
              loadEnvelope(env, sourceProvider).map { loadedEnvelope =>
                offsetStore.addInflight(loadedEnvelope)
                Some(loadedEnvelope)
              }
            case Duplicate =>
              Future.successful(None)
            case RejectedSeqNr =>
              triggerReplayIfPossible(sourceProvider, offsetStore, env)
              Future.successful(None)
            case RejectedBacktrackingSeqNr =>
              if (triggerReplayIfPossible(sourceProvider, offsetStore, env))
                Future.successful(None)
              else
                throwRejectedEnvelope(sourceProvider, env)
          }
      }
      .collect {
        case Some(env) =>
          env
      }
      .via(handler)
  }

  private def triggerReplayIfPossible[Offset, Envelope](
      sourceProvider: SourceProvider[Offset, Envelope],
      offsetStore: R2dbcOffsetStore,
      envelope: Envelope): Boolean = {
    envelope match {
      case env: EventEnvelope[Any @unchecked] if env.sequenceNr > 1 =>
        sourceProvider match {
          case provider: CanTriggerReplay =>
            val fromSeqNr = offsetStore.storedSeqNr(env.persistenceId) + 1
            provider.triggerReplay(env.persistenceId, fromSeqNr)
            true
          case _ =>
            false // no replay support for other source providers
        }
      case _ =>
        false // no replay support for non typed envelopes
    }
  }

  private def throwRejectedEnvelope[Offset, Envelope](
      sourceProvider: SourceProvider[Offset, Envelope],
      envelope: Envelope): Nothing = {
    extractOffsetPidSeqNr(sourceProvider, envelope) match {
      case OffsetPidSeqNr(_, Some((pid, seqNr))) =>
        throw new RejectedEnvelope(
          s"Rejected envelope from backtracking, persistenceId [$pid], seqNr [$seqNr] due to unexpected sequence number.")
      case OffsetPidSeqNr(_, None) =>
        throw new RejectedEnvelope(s"Rejected envelope from backtracking.")
    }
  }

  /**
   * The offset of a skipped envelope is only saved if it is inflight, and later envelopes for the same persistence id
   * are rejected if there is a gap in the sequence numbers. An envelope that was accepted, but then skipped by the
   * recovery strategy because the user handler failed, must therefore also be added as inflight. For a grouped handler
   * that is all accepted envelopes of the group, also when one of them could not be loaded.
   *
   * Envelopes that were rejected are not added, because that would hide missing events. A single envelope that could not
   * be loaded, when the handler is not grouped, is not added either.
   */
  private trait InflightWhenSkipped[Envelope] extends HandlerWithSkip {
    // envelopes, or groups of envelopes, are processed one at a time, but not by the same thread
    @volatile private var failed: immutable.Seq[Envelope] = Nil

    protected def inflightOffsetStore: R2dbcOffsetStore

    protected def clearFailed(): Unit =
      failed = Nil

    protected def trackFailed(envelopes: immutable.Seq[Envelope])(process: => Future[Done])(
        implicit ec: ExecutionContext): Future[Done] =
      // also covers that the user handler throws instead of returning a failed Future
      Future.delegate(process).recoverWith {
        case exc =>
          failed = envelopes
          Future.failed(exc)
      }

    override def skipped(): Unit = {
      val envelopes = failed
      if (envelopes.nonEmpty) inflightOffsetStore.addInflights(envelopes)
      clearFailed()
    }
  }

  @nowarn("msg=never used")
  abstract class AdaptedR2dbcHandler[E](val delegate: R2dbcHandler[E])(
      implicit
      ec: ExecutionContext,
      system: ActorSystem[?])
      extends Handler[E] {

    override def start(): Future[Done] =
      delegate.start()

    override def stop(): Future[Done] =
      delegate.stop()
  }

  @nowarn("msg=never used")
  abstract class AdaptedHandler[E](val delegate: Handler[E])(implicit ec: ExecutionContext, system: ActorSystem[?])
      extends Handler[E] {

    override def start(): Future[Done] =
      delegate.start()

    override def stop(): Future[Done] =
      delegate.stop()
  }

}

/**
 * INTERNAL API
 */
@InternalApi
private[projection] class R2dbcProjectionImpl[Offset, Envelope](
    val projectionId: ProjectionId,
    r2dbcSettings: R2dbcProjectionSettings,
    settingsOpt: Option[ProjectionSettings],
    sourceProvider: SourceProvider[Offset, Envelope],
    restartBackoffOpt: Option[RestartSettings],
    val offsetStrategy: OffsetStrategy,
    handlerStrategy: HandlerStrategy,
    override val statusObserver: StatusObserver[Envelope],
    offsetStore: R2dbcOffsetStore)
    extends scaladsl.ExactlyOnceProjection[Offset, Envelope]
    with javadsl.ExactlyOnceProjection[Offset, Envelope]
    with scaladsl.GroupedProjection[Offset, Envelope]
    with javadsl.GroupedProjection[Offset, Envelope]
    with scaladsl.AtLeastOnceProjection[Offset, Envelope]
    with javadsl.AtLeastOnceProjection[Offset, Envelope]
    with scaladsl.AtLeastOnceFlowProjection[Offset, Envelope]
    with javadsl.AtLeastOnceFlowProjection[Offset, Envelope]
    with SettingsImpl[R2dbcProjectionImpl[Offset, Envelope]]
    with InternalProjection {

  private def copy(
      settingsOpt: Option[ProjectionSettings] = this.settingsOpt,
      restartBackoffOpt: Option[RestartSettings] = this.restartBackoffOpt,
      offsetStrategy: OffsetStrategy = this.offsetStrategy,
      handlerStrategy: HandlerStrategy = this.handlerStrategy,
      statusObserver: StatusObserver[Envelope] = this.statusObserver): R2dbcProjectionImpl[Offset, Envelope] =
    new R2dbcProjectionImpl(
      projectionId,
      r2dbcSettings,
      settingsOpt,
      sourceProvider,
      restartBackoffOpt,
      offsetStrategy,
      handlerStrategy,
      statusObserver,
      offsetStore)

  type ReadOffset = () => Future[Option[Offset]]

  /*
   * Build the final ProjectionSettings to use, if currently set to None fallback to values in config file
   */
  private def settingsOrDefaults(implicit system: ActorSystem[?]): ProjectionSettings = {
    val settings = settingsOpt.getOrElse(ProjectionSettings(system))
    restartBackoffOpt match {
      case None    => settings
      case Some(r) => settings.copy(restartBackoff = r)
    }
  }

  override def withRestartBackoffSettings(restartBackoff: RestartSettings): R2dbcProjectionImpl[Offset, Envelope] =
    copy(restartBackoffOpt = Some(restartBackoff))

  override def withSaveOffset(
      afterEnvelopes: Int,
      afterDuration: FiniteDuration): R2dbcProjectionImpl[Offset, Envelope] =
    copy(offsetStrategy = offsetStrategy
      .asInstanceOf[AtLeastOnce]
      .copy(afterEnvelopes = Some(afterEnvelopes), orAfterDuration = Some(afterDuration)))

  override def withGroup(
      groupAfterEnvelopes: Int,
      groupAfterDuration: FiniteDuration): R2dbcProjectionImpl[Offset, Envelope] =
    copy(handlerStrategy = handlerStrategy
      .asInstanceOf[GroupedHandlerStrategy[Envelope]]
      .copy(afterEnvelopes = Some(groupAfterEnvelopes), orAfterDuration = Some(groupAfterDuration)))

  override def withRecoveryStrategy(
      recoveryStrategy: HandlerRecoveryStrategy): R2dbcProjectionImpl[Offset, Envelope] = {
    val newStrategy = offsetStrategy match {
      case s: ExactlyOnce           => s.copy(recoveryStrategy = Some(recoveryStrategy))
      case s: AtLeastOnce           => s.copy(recoveryStrategy = Some(recoveryStrategy))
      case s: OffsetStoredByHandler => s.copy(recoveryStrategy = Some(recoveryStrategy))
      // NOTE: AtMostOnce has its own withRecoveryStrategy variant
      // this method is not available for AtMostOnceProjection
      case s: AtMostOnce => s
    }
    copy(offsetStrategy = newStrategy)
  }

  override def withStatusObserver(observer: StatusObserver[Envelope]): R2dbcProjectionImpl[Offset, Envelope] =
    copy(statusObserver = observer)

  private[projection] def actorHandlerInit[T]: Option[ActorHandlerInit[T]] =
    handlerStrategy.actorHandlerInit

  /**
   * INTERNAL API Return a RunningProjection
   */
  override private[projection] def run()(implicit system: ActorSystem[?]): RunningProjection =
    new R2dbcInternalProjectionState(settingsOrDefaults).newRunningInstance()

  /**
   * INTERNAL API
   *
   * This method returns the projection Source mapped with user 'handler' function, but before any sink attached. This
   * is mainly intended to be used by the TestKit allowing it to attach a TestSink to it.
   */
  override private[projection] def mappedSource()(implicit system: ActorSystem[?]): Source[Done, Future[Done]] =
    new R2dbcInternalProjectionState(settingsOrDefaults).mappedSource()

  private class R2dbcInternalProjectionState(settings: ProjectionSettings)(implicit val system: ActorSystem[?])
      extends InternalProjectionState[Offset, Envelope](
        projectionId,
        sourceProvider,
        offsetStrategy,
        handlerStrategy,
        statusObserver,
        settings) {

    implicit val executionContext: ExecutionContext = system.executionContext
    override val logger: LoggingAdapter = Logging(system.classicSystem, classOf[R2dbcProjectionImpl[?, ?]])

    override def readPaused(): Future[Boolean] =
      offsetStore.readManagementState().map(_.exists(_.paused))

    override def readOffsets(): Future[Option[Offset]] =
      offsetStore.readOffset()

    // Called from InternalProjectionState.saveOffsetAndReport
    override def saveOffset(projectionId: ProjectionId, offset: Offset): Future[Done] = {
      // need the envelope to be able to call offsetStore.saveOffset
      // FIXME maybe we can cleanup this mess when moving R2dbcProjection to the Pekko Projections repository? This is all internal api.
      throw new IllegalStateException(
        "Unexpected call to saveOffset. It should have called saveOffsetAndReport. Please report bug at https://github.com/apache/pekko-persistence-r2dbc/issues")
    }

    override protected def saveOffsetAndReport(
        projectionId: ProjectionId,
        projectionContext: ProjectionContextImpl[Offset, Envelope],
        batchSize: Int): Future[Done] = {
      import R2dbcProjectionImpl.FutureDone
      val envelope = projectionContext.envelope

      // For exactlyOnce this is only called when the envelope is skipped. The adapted handler has then added the
      // envelope as inflight if it was accepted, see InflightWhenSkipped. A rejected envelope is not inflight.
      if (offsetStore.isInflight(envelope)) {
        val offset = extractOffsetPidSeqNr(projectionContext.offset, envelope)
        offsetStore
          .saveOffset(offset)
          .map { done =>
            try {
              statusObserver.offsetProgress(projectionId, envelope)
            } catch {
              case NonFatal(_) => // ignore
            }
            getTelemetry().onOffsetStored(batchSize)
            done
          }

      } else {
        FutureDone
      }
    }

    override protected def saveOffsetsAndReport(
        projectionId: ProjectionId,
        batch: Seq[ProjectionContextImpl[Offset, Envelope]]): Future[Done] = {
      import R2dbcProjectionImpl.FutureDone

      // For exactlyOnce this is only called when the group is skipped. The adapted handler has then added the
      // accepted envelopes of the group as inflight, see InflightWhenSkipped. Rejected envelopes are not inflight.
      val acceptedContexts =
        batch.iterator.filter { ctx =>
          val env = ctx.envelope
          offsetStore.isInflight(env)
        }.toVector

      if (acceptedContexts.isEmpty) {
        FutureDone
      } else {
        val offsets = acceptedContexts.map(ctx => extractOffsetPidSeqNr(ctx.offset, ctx.envelope))
        offsetStore
          .saveOffsets(offsets)
          .map { done =>
            val batchSize = acceptedContexts.map { _.groupSize }.sum
            val last = acceptedContexts.last
            try {
              statusObserver.offsetProgress(projectionId, last.envelope)
            } catch {
              case NonFatal(_) => // ignore
            }
            getTelemetry().onOffsetStored(batchSize)
            done
          }
      }
    }

    private[projection] def newRunningInstance(): RunningProjection =
      new R2dbcRunningProjection(RunningProjection.withBackoff(() => this.mappedSource(), settings), this)
  }

  private class R2dbcRunningProjection(source: Source[Done, ?], projectionState: R2dbcInternalProjectionState)(
      implicit
      system: ActorSystem[?])
      extends RunningProjection
      with RunningProjectionManagement[Offset] {

    private val streamDone = source.run()

    // The periodic deletes of old timestamp offsets are only running while this run of the projection is running.
    // Scheduled after source.run(), so that nothing is scheduled if the materialization throws. Cancelled when the
    // stream completes, also when it gives up after max-restarts, and each run only cancels its own task.
    private val deleteTask = offsetStore.scheduleDeleteTask()
    streamDone.onComplete(_ => deleteTask.cancel())(ExecutionContext.parasitic)

    override def stop(): Future[Done] = {
      deleteTask.cancel()
      projectionState.killSwitch.shutdown()
      // if the handler is retrying it will be aborted by this,
      // otherwise the stream would not be completed by the killSwitch until after all retries
      projectionState.abort.failure(AbortProjectionException)
      streamDone
    }

    // RunningProjectionManagement
    override def getOffset(): Future[Option[Offset]] = {
      offsetStore.getOffset()
    }

    // RunningProjectionManagement
    override def setOffset(offset: Option[Offset]): Future[Done] = {
      offset match {
        case Some(o) => offsetStore.managementSetOffset(o)
        case None    => offsetStore.managementClearOffset()
      }
    }

    // RunningProjectionManagement
    override def getManagementState(): Future[Option[ManagementState]] =
      offsetStore.readManagementState()

    // RunningProjectionManagement
    override def setPaused(paused: Boolean): Future[Done] =
      offsetStore.savePaused(paused)
  }

}
