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

import scala.concurrent.ExecutionContext
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.matching.Regex

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.typed.scaladsl.LoggerOps
import pekko.annotation.InternalApi
import pekko.persistence.Persistence
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.CurrentEventsByPersistenceIdTypedQuery
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.ReplicaId
import pekko.persistence.typed.ReplicationId
import pekko.projection.grpc.internal.proto.EntityIdOffset
import pekko.projection.grpc.internal.proto.FilterCriteria
import pekko.projection.grpc.internal.proto.PersistenceIdSeqNr
import pekko.projection.grpc.internal.proto.StreamIn
import pekko.stream.Attributes
import pekko.stream.BidiShape
import pekko.stream.Inlet
import pekko.stream.Outlet
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.SinkQueueWithCancel
import pekko.stream.scaladsl.Source
import pekko.stream.stage.GraphStage
import pekko.stream.stage.GraphStageLogic
import pekko.stream.stage.InHandler
import pekko.stream.stage.OutHandler

import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object FilterStage {
  private val ReplicationIdSeparator = '|'

  object Filter {
    val empty: Filter = Filter(Set.empty, Set.empty, Set.empty, Set.empty, Map.empty, Map.empty, Map.empty)
  }

  final case class Filter(
      includeTags: Set[String],
      excludeTags: Set[String],
      includePersistenceIds: Set[String],
      excludePersistenceIds: Set[String],
      includeRegexEntityIds: Map[String, Regex],
      excludeRegexEntityIds: Map[String, Regex],
      includeTopics: Map[String, EventEnvelope[?] => Boolean]) {

    def addIncludeTags(tags: Iterable[String]): Filter =
      copy(includeTags = includeTags ++ tags)

    def removeIncludeTags(tags: Iterable[String]): Filter =
      copy(includeTags = includeTags -- tags)

    def addIncludeTopics(expressions: Iterable[String], tagPrefix: String): Filter = {
      val added = expressions.iterator.filterNot(includeTopics.contains).map { expression =>
        expression -> TopicFilter(expression, tagPrefix)
      }
      copy(includeTopics = includeTopics ++ added)
    }

    def removeIncludeTopics(expressions: Iterable[String]): Filter =
      copy(includeTopics = includeTopics -- expressions)

    def addExcludeTags(tags: Iterable[String]): Filter =
      copy(excludeTags = excludeTags ++ tags)

    def removeExcludeTags(tags: Iterable[String]): Filter =
      copy(excludeTags = excludeTags -- tags)

    def addIncludePersistenceIds(pids: Iterable[String]): Filter =
      copy(includePersistenceIds = includePersistenceIds ++ pids)

    def removeIncludePersistenceIds(pids: Iterable[String]): Filter =
      copy(includePersistenceIds = includePersistenceIds -- pids)

    def addExcludePersistenceIds(pids: Iterable[String]): Filter =
      copy(excludePersistenceIds = excludePersistenceIds ++ pids)

    def removeExcludePersistenceIds(pids: Iterable[String]): Filter =
      copy(excludePersistenceIds = excludePersistenceIds -- pids)

    def addExcludeRegexEntityIds(reqexStr: Iterable[String]): Filter =
      copy(excludeRegexEntityIds = excludeRegexEntityIds ++ reqexStr.map(s => s -> s.r))

    def removeExcludeRegexEntityIds(reqexStr: Iterable[String]): Filter =
      copy(excludeRegexEntityIds = excludeRegexEntityIds -- reqexStr)

    def addIncludeRegexEntityIds(reqexStr: Iterable[String]): Filter =
      copy(includeRegexEntityIds = includeRegexEntityIds ++ reqexStr.map(s => s -> s.r))

    def removeIncludeRegexEntityIds(reqexStr: Iterable[String]): Filter =
      copy(includeRegexEntityIds = includeRegexEntityIds -- reqexStr)

    /**
     * Exclude criteria are evaluated first.
     * Returns `true` if no matching exclude criteria.
     * If an exclude criteria is matching the include criteria are evaluated.
     * Returns `true` if there is a matching include criteria, otherwise `false`.
     */
    def matches(env: EventEnvelope[?]): Boolean = {
      val pid = env.persistenceId

      def matchesRegexEntityIds(regexValues: Iterable[Regex]): Boolean = {
        val entityId = PersistenceId.extractEntityId(pid)
        regexValues.exists {
          _.pattern.matcher(entityId).matches()
        }
      }

      def matchesExcludeRegexEntityIds: Boolean =
        matchesRegexEntityIds(excludeRegexEntityIds.values)

      def matchesIncludeRegexEntityIds: Boolean =
        matchesRegexEntityIds(includeRegexEntityIds.values)

      if (env.tags.intersect(excludeTags).nonEmpty || excludePersistenceIds.contains(pid) ||
        matchesExcludeRegexEntityIds) {
        env.tags.intersect(includeTags).nonEmpty || includePersistenceIds.contains(pid) ||
        matchesIncludeRegexEntityIds ||
        (includeTopics.nonEmpty && includeTopics.valuesIterator.exists(_(env)))
      } else {
        true
      }
    }
  }

  /**
   * Construct the full persistenceId from the entity id, which may include a replica id.
   */
  def mapEntityIdToPid(entityType: String, entityId: String): String = {
    if (entityId.indexOf(ReplicationIdSeparator) < 0)
      PersistenceId(entityType, entityId).id
    else
      ReplicationId.fromString(s"$entityType$ReplicationIdSeparator$entityId").persistenceId.id
  }

  /**
   * @param topicTagPrefix the tag prefix that marks the topics of an event
   * @param mapEntityIdsToPids translate entity ids to the persistence ids that are relevant for the stream
   */
  def updateFilter(
      filter: Filter,
      criteria: Iterable[FilterCriteria],
      topicTagPrefix: String,
      mapEntityIdsToPids: Seq[String] => Seq[String]): Filter =
    criteria.foldLeft(filter) {
      case (acc, criteria) =>
        criteria.message match {
          case FilterCriteria.Message.IncludeTags(include) =>
            acc.addIncludeTags(include.tags)
          case FilterCriteria.Message.RemoveIncludeTags(include) =>
            acc.removeIncludeTags(include.tags)
          case FilterCriteria.Message.IncludeTopics(include) =>
            acc.addIncludeTopics(include.expressions, topicTagPrefix)
          case FilterCriteria.Message.RemoveIncludeTopics(remove) =>
            acc.removeIncludeTopics(remove.expressions)
          case FilterCriteria.Message.ExcludeTags(exclude) =>
            acc.addExcludeTags(exclude.tags)
          case FilterCriteria.Message.RemoveExcludeTags(exclude) =>
            acc.removeExcludeTags(exclude.tags)
          case FilterCriteria.Message.IncludeEntityIds(include) =>
            val pids = mapEntityIdsToPids(include.entityIdOffset.map(_.entityId))
            acc.addIncludePersistenceIds(pids)
          case FilterCriteria.Message.RemoveIncludeEntityIds(include) =>
            val pids = mapEntityIdsToPids(include.entityIds)
            acc.removeIncludePersistenceIds(pids)
          case FilterCriteria.Message.ExcludeEntityIds(exclude) =>
            val pids = mapEntityIdsToPids(exclude.entityIds)
            acc.addExcludePersistenceIds(pids)
          case FilterCriteria.Message.RemoveExcludeEntityIds(exclude) =>
            val pids = mapEntityIdsToPids(exclude.entityIds)
            acc.removeExcludePersistenceIds(pids)
          case FilterCriteria.Message.ExcludeMatchingEntityIds(excludeRegex) =>
            acc.addExcludeRegexEntityIds(excludeRegex.matching)
          case FilterCriteria.Message.IncludeMatchingEntityIds(includeRegex) =>
            acc.addIncludeRegexEntityIds(includeRegex.matching)
          case FilterCriteria.Message.RemoveExcludeMatchingEntityIds(excludeRegex) =>
            acc.removeExcludeRegexEntityIds(excludeRegex.matching)
          case FilterCriteria.Message.RemoveIncludeMatchingEntityIds(includeRegex) =>
            acc.removeIncludeRegexEntityIds(includeRegex.matching)
          case FilterCriteria.Message.Empty =>
            acc
        }
    }

  private case class ReplayEnvelope(persistenceId: String, env: Option[EventEnvelope[Any]])

  private case class ReplaySession(fromSeqNr: Long, queue: SinkQueueWithCancel[EventEnvelope[Any]])

}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] class FilterStage(
    streamId: String,
    entityType: String,
    sliceRange: Range,
    var initFilter: Iterable[FilterCriteria],
    replaySource: (String, Long) => Source[EventEnvelope[Any], NotUsed],
    val producerFilter: EventEnvelope[Any] => Boolean,
    replayParallelism: Int,
    topicTagPrefix: String)
    extends GraphStage[BidiShape[StreamIn, NotUsed, EventEnvelope[Any], EventEnvelope[Any]]] {

  def this(
      streamId: String,
      entityType: String,
      sliceRange: Range,
      initFilter: Iterable[FilterCriteria],
      currentEventsByPersistenceIdQuery: CurrentEventsByPersistenceIdTypedQuery,
      producerFilter: EventEnvelope[Any] => Boolean,
      replayParallelism: Int,
      topicTagPrefix: String) =
    this(
      streamId,
      entityType,
      sliceRange,
      initFilter,
      (pid: String, from: Long) =>
        currentEventsByPersistenceIdQuery.currentEventsByPersistenceIdTyped[Any](
          pid, from, Long.MaxValue),
      producerFilter,
      replayParallelism,
      topicTagPrefix)

  private val log = LoggerFactory.getLogger(classOf[FilterStage])

  import FilterStage._
  private val inReq = Inlet[StreamIn]("in1")
  private val inEnv = Inlet[EventEnvelope[Any]]("in2")
  private val outNotUsed = Outlet[NotUsed]("out1")
  private val outEnv = Outlet[EventEnvelope[Any]]("out2")
  override val shape = BidiShape(inReq, outNotUsed, inEnv, outEnv)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new GraphStageLogic(shape) {

      private var persistence: Persistence = null

      // only one pull replay stream -> async callback at a time
      private var replayHasBeenPulled = false
      private var pendingReplayRequests: Vector[PersistenceIdSeqNr] = Vector.empty
      // several replay streams may be in progress at the same time
      private var replayInProgress: Map[String, ReplaySession] = Map.empty
      private val replayCallback = getAsyncCallback[Try[ReplayEnvelope]] {
        case Success(replayEnv) => onReplay(replayEnv)
        case Failure(exc)       => failStage(exc)
      }

      private var replicaId: Option[ReplicaId] = None

      private val logPrefix = s"$streamId (${sliceRange.min}-${sliceRange.max})"

      override def preStart(): Unit = {
        persistence = Persistence(materializer.system)
        updateFilter(initFilter)
        replayFromFilterCriteria(initFilter)
        initFilter = Nil // for GC
      }

      override def postStop(): Unit = {
        // replay streams that are still in progress would otherwise be leaked
        replayInProgress.valuesIterator.foreach(_.queue.cancel())
        replayInProgress = Map.empty
      }

      private def onReplay(replayEnv: ReplayEnvelope): Unit = {
        def replayCompleted(): Unit = {
          replayInProgress -= replayEnv.persistenceId
          pullInEnvOrReplay()
        }

        replayHasBeenPulled = false

        replayEnv match {
          case ReplayEnvelope(_, Some(env)) =>
            // the predicate to replay events from start for a given pid
            // Note: we do not apply the filter here as that may be what triggered the replay
            log.traceN(
              "Stream [{}]: Push replayed event persistenceId [{}], seqNr [{}]",
              logPrefix,
              env.persistenceId,
              env.sequenceNr)
            push(outEnv, env)

          case ReplayEnvelope(persistenceId, None) =>
            log.debug2("Stream [{}]: Completed replay of persistenceId [{}]", logPrefix, persistenceId)
            replayCompleted()
        }
      }

      private def tryPullReplay(pid: String): Unit = {
        if (!replayHasBeenPulled && isAvailable(outEnv) && !hasBeenPulled(inEnv)) {
          log.trace2("Stream [{}]: tryPullReplay persistenceId [{}}]", logPrefix, pid)
          val next =
            replayInProgress(pid).queue.pull().map(ReplayEnvelope(pid, _))(ExecutionContext.parasitic)
          next.value match {
            case None =>
              replayHasBeenPulled = true
              next.onComplete(replayCallback.invoke)(ExecutionContext.parasitic)
            case Some(Success(replayEnv)) =>
              onReplay(replayEnv)
            case Some(Failure(exc)) =>
              failStage(exc)
          }
        }
      }

      private var filter = Filter.empty

      private def updateFilter(criteria: Iterable[FilterCriteria]): Unit = {
        filter = FilterStage.updateFilter(filter, criteria, topicTagPrefix, mapEntityIdToPidHandledByThisStream)
        log.trace2("Stream [{}]: updated filter to [{}}]", logPrefix, filter)
      }

      private def replicaIdHandledByThisStream(pid: String): Boolean = {
        replicaId match {
          case None     => true
          case Some(id) =>
            !ReplicationId.isReplicationId(pid) || ReplicationId.fromString(pid).replicaId == id
        }
      }

      // extractEntityType may throw for malformed persistence ids, which are then treated as not handled
      private def entityTypeHandledByThisStream(pid: String): Boolean =
        Try(PersistenceId.extractEntityType(pid)).toOption.contains(entityType)

      private def sliceHandledByThisStream(pid: String): Boolean = {
        val slice = persistence.sliceForPersistenceId(pid)
        sliceRange.contains(slice)
      }

      // Translate the streamId to the entityType and thereby constructing the full persistenceId.
      private def mapEntityIdToPidHandledByThisStream(entityIds: Seq[String]): Seq[String] =
        entityIds
          .map(mapEntityIdToPid(entityType, _))
          .filter(sliceHandledByThisStream)

      // Translate the streamId to the entityType and thereby constructing the full persistenceId.
      private def mapEntityIdOffsetToPidHandledByThisStream(
          entityIdOffsets: Seq[EntityIdOffset]): Seq[PersistenceIdSeqNr] =
        entityIdOffsets.flatMap { offset =>
          val pid = mapEntityIdToPid(entityType, offset.entityId)
          if (sliceHandledByThisStream(pid)) Some(PersistenceIdSeqNr(pid, offset.seqNr))
          else None
        }

      private def replayFromFilterCriteria(criteria: Iterable[FilterCriteria]): Unit = {
        criteria.foreach {
          _.message match {
            case FilterCriteria.Message.IncludeEntityIds(include) =>
              replayAll(mapEntityIdOffsetToPidHandledByThisStream(include.entityIdOffset))
            case _ =>
          }
        }
      }

      private def replayAll(persistenceIdOffsets: Iterable[PersistenceIdSeqNr]): Unit = {
        persistenceIdOffsets.foreach { offset =>
          if (offset.seqNr >= 1)
            replay(offset)
          // FIXME seqNr 0 would be to support a mode where we only deliver events after the include filter
          // change. In that case we must have a way to signal to the R2dbcOffsetStore that the
          // first seqNr of that new pid is ok to pass through even though it isn't 1
          // and the offset store doesn't know about previous seqNr.
        }
      }

      private def replay(persistenceIdOffset: PersistenceIdSeqNr): Unit = {
        val fromSeqNr = persistenceIdOffset.seqNr
        val pid = persistenceIdOffset.persistenceId
        if (!entityTypeHandledByThisStream(pid)) {
          log.debugN(
            "Stream [{}]: Ignoring replay of persistenceId [{}], entity type is not [{}]",
            logPrefix,
            pid,
            entityType)
        } else if (replicaIdHandledByThisStream(pid) && sliceHandledByThisStream(pid)) {
          val sameInProgress =
            replayInProgress.get(pid) match {
              case Some(replay) if replay.fromSeqNr == fromSeqNr =>
                // no point in cancel and starting new from same seqNr
                true
              case Some(replay) =>
                log.debug2("Stream [{}]: Cancel replay of persistenceId [{}], replaced by new replay", logPrefix, pid)
                replay.queue.cancel()
                replayInProgress -= pid
                false
              case None =>
                false
            }

          if (sameInProgress) {
            log.debugN(
              "Stream [{}]: Replay of persistenceId [{}] already in progress from seqNr [{}], replaced by new replay",
              logPrefix,
              pid,
              fromSeqNr)
          } else if (replayInProgress.size < replayParallelism) {
            log.debugN("Stream [{}]: Starting replay of persistenceId [{}], from seqNr [{}]", logPrefix, pid, fromSeqNr)
            val queue =
              replaySource(pid, fromSeqNr).runWith(Sink.queue())(materializer)
            replayInProgress = replayInProgress.updated(pid, ReplaySession(fromSeqNr, queue))
            tryPullReplay(pid)
          } else {
            log.debugN("Stream [{}]: Queueing replay of persistenceId [{}], from seqNr [{}]", logPrefix, pid, fromSeqNr)
            pendingReplayRequests = pendingReplayRequests.filterNot(_.persistenceId == pid) :+ persistenceIdOffset
          }
        }
      }

      private def pullInEnvOrReplay(): Unit = {
        if (replayInProgress.size < replayParallelism && pendingReplayRequests.nonEmpty) {
          val pendingEntityOffset = pendingReplayRequests.head
          pendingReplayRequests = pendingReplayRequests.tail
          replay(pendingEntityOffset)
        }

        if (replayInProgress.isEmpty) {
          log.trace("Stream [{}]: Pull inEnv", logPrefix)
          pull(inEnv)
        } else {
          tryPullReplay(replayInProgress.head._1)
        }
      }

      setHandler(
        inReq,
        new InHandler {
          override def onPush(): Unit = {
            grab(inReq) match {
              case StreamIn(StreamIn.Message.Filter(filterReq), _) =>
                log.debug2("Stream [{}]: Filter update requested [{}]", logPrefix, filterReq.criteria)
                updateFilter(filterReq.criteria)
                replayFromFilterCriteria(filterReq.criteria)

              case StreamIn(StreamIn.Message.Replay(replayReq), _) =>
                if (replayReq.persistenceIdOffset.nonEmpty) {
                  log.debug2("Stream [{}]: Replay requested for [{}]", logPrefix, replayReq.persistenceIdOffset)
                  // FIXME for RES, can we check if the replicaId is handled by this stream, to avoid unnecessary replay queries
                  replayAll(replayReq.persistenceIdOffset)
                }

              case StreamIn(StreamIn.Message.Init(_), _) =>
                log.warn("Stream [{}]: Init request can only be used as the first message", logPrefix)
                throw new IllegalStateException("Init request can only be used as the first message")

              case StreamIn(other, _) =>
                log.warn2("Stream [{}]: Unknown StreamIn request [{}]", logPrefix, other.getClass.getName)
            }

            pull(inReq)
          }
        })

      setHandler(
        inEnv,
        new InHandler {
          override def onPush(): Unit = {
            val env = grab(inEnv)
            val pid = env.persistenceId

            // replicaId is used for validation of replay requests, to avoid replay for other replicas
            if (replicaId.isEmpty && ReplicationId.isReplicationId(pid))
              replicaId = Some(ReplicationId.fromString(pid).replicaId)

            // Note that the producer filter has higher priority - if a producer decides to filter events out the consumer
            // can never include them
            if (producerFilter(env) && filter.matches(env)) {
              log.traceN("Stream [{}]: Push event persistenceId [{}], seqNr [{}]", logPrefix, pid, env.sequenceNr)
              push(outEnv, env)
            } else {
              log.debugN("Stream [{}]: Filter out event persistenceId [{}], seqNr [{}]", logPrefix, pid, env.sequenceNr)
              pullInEnvOrReplay()
            }
          }
        })

      setHandler(outNotUsed,
        new OutHandler {
          override def onPull(): Unit = {
            pull(inReq)
          }
        })

      setHandler(outEnv,
        new OutHandler {
          override def onPull(): Unit = {
            log.trace("Stream [{}]: onPull outEnv", logPrefix)
            pullInEnvOrReplay()
          }
        })
    }

}
