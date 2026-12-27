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

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

import scala.concurrent.duration._
import scala.util.Failure
import scala.util.Success

import org.apache.pekko
import pekko.actor.typed.ActorRef
import pekko.actor.typed.Behavior
import pekko.actor.typed.scaladsl.ActorContext
import pekko.actor.typed.scaladsl.Behaviors
import pekko.annotation.InternalApi
import pekko.projection.grpc.consumer.ConsumerFilter
import pekko.util.Timeout

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object ConsumerFilterRegistry {
  import ConsumerFilter._

  sealed trait InternalCommand extends Command

  final case class FilterUpdated(streamId: String, criteria: Seq[FilterCriteria]) extends InternalCommand

  private final case class SubscriberTerminated(subscriber: Subscriber) extends InternalCommand

  private final case class Subscriber(streamId: String, ref: ActorRef[SubscriberCommand])

  /**
   * Creates the behavior of the store for a stream id. The second parameter is where the store sends
   * the filter after it has been updated.
   */
  type StoreFactory = (String, ActorRef[FilterUpdated]) => Behavior[ConsumerFilterStore.Command]

  def apply(settings: ConsumerFilterSettings): Behavior[Command] =
    Behaviors.setup { context =>
      val system = context.system
      apply((streamId, notifyUpdatesTo) => ConsumerFilterStore(system, settings, streamId, notifyUpdatesTo))
    }

  def apply(storeFactory: StoreFactory): Behavior[Command] =
    Behaviors.setup { context =>
      new ConsumerFilterRegistry(context, storeFactory).behavior(Map.empty, Map.empty)
    }

}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] class ConsumerFilterRegistry(
    context: ActorContext[ConsumerFilter.Command],
    storeFactory: ConsumerFilterRegistry.StoreFactory) {
  import ConsumerFilter._
  import ConsumerFilterRegistry._

  private def behavior(
      subscribers: Map[Subscriber, Seq[FilterCriteria]],
      stores: Map[String, ActorRef[ConsumerFilterStore.Command]]): Behavior[Command] = {

    def getOrCreateStore(streamId: String): ActorRef[ConsumerFilterStore.Command] = {
      stores.get(streamId) match {
        case Some(store) => store
        case None        =>
          context.spawn(storeFactory(streamId, context.self), URLEncoder.encode(streamId, StandardCharsets.UTF_8.name))
      }
    }

    def publishUpdatedFilterToSubscribers(
        streamId: String,
        filter: Seq[FilterCriteria]): Map[Subscriber, Seq[FilterCriteria]] = {
      subscribers.map {
        case (sub, subFilter) =>
          if (sub.streamId == streamId) {
            val diff = ConsumerFilter.createDiff(subFilter, filter)
            if (diff.nonEmpty)
              sub.ref ! UpdateFilter(streamId, diff)
            sub -> filter
          } else {
            sub -> subFilter
          }
      }
    }

    def publishToSubscribers(cmd: SubscriberCommand): Unit = {
      context.log.debug("Publish command [{}] to subscribers", cmd)
      subscribers.foreach {
        case (sub, _) =>
          if (sub.streamId == cmd.streamId)
            sub.ref ! cmd
      }
    }

    Behaviors
      .receiveMessage {
        case Subscribe(streamId, initCriteria, subscriberRef) =>
          val subscriber = Subscriber(streamId, subscriberRef)
          context.watchWith(subscriberRef, SubscriberTerminated(subscriber))
          // eagerly start the store
          val store = getOrCreateStore(streamId)

          // trigger a refresh from current filter so that updates between the initCriteria and the Subscribe is flushed
          // to the new subscriber
          implicit val askTimeout: Timeout = 10.seconds
          context
            .ask[ConsumerFilterStore.GetFilter, ConsumerFilter.CurrentFilter](store, ConsumerFilterStore.GetFilter(_)) {
              case Success(ConsumerFilter.CurrentFilter(_, criteria)) => FilterUpdated(streamId, criteria)
              case Failure(_)                                         =>
                context.log
                  .debug("Ask of current filter failed when subscriber for streamId [{}] registered.", streamId)
                null // ignore, it will be ok on next update anyway
            }

          require(!ConsumerFilter.hasRemoveCriteria(initCriteria), "Unexpected RemoveCriteria in a initCriteria")
          behavior(subscribers.updated(subscriber, initCriteria), stores.updated(streamId, store))

        case cmd: UpdateFilter =>
          val store = getOrCreateStore(cmd.streamId)
          store ! ConsumerFilterStore.UpdateFilter(cmd.criteria)

          behavior(subscribers, stores.updated(cmd.streamId, store))

        case GetFilter(streamId, replyTo) =>
          val store = getOrCreateStore(streamId)
          store ! ConsumerFilterStore.GetFilter(replyTo)

          behavior(subscribers, stores.updated(streamId, store))

        case cmd: Replay =>
          publishToSubscribers(cmd)
          Behaviors.same

        case internalCommand: InternalCommand =>
          // extra match for compiler exhaustiveness check
          internalCommand match {
            case FilterUpdated(streamId, criteria) =>
              val newSubscribers = publishUpdatedFilterToSubscribers(streamId, criteria)
              behavior(newSubscribers, stores)

            case SubscriberTerminated(subscriber) =>
              // The store is kept when there are no more subscribers of the streamId. Stopping it would drop
              // commands that have already been sent to it, and the stream may be restarted before the store
              // has terminated. There is at most one store for each streamId.
              behavior(subscribers - subscriber, stores)
          }

        case unknown: Command =>
          // Command is not sealed because in different file
          throw new IllegalArgumentException(s"Unexpected Command [${unknown.getClass.getName}]. This is a bug.")

      }
  }

}
