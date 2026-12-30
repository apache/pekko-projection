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

package docs.state

import org.apache.pekko
import pekko.Done
import pekko.actor.typed.ActorRef
import pekko.actor.typed.Behavior
import pekko.cluster.sharding.typed.scaladsl.EntityTypeKey
import pekko.persistence.typed.PersistenceId

// #changeEventHandler
import pekko.persistence.typed.state.scaladsl.ChangeEventHandler
import pekko.persistence.typed.state.scaladsl.DurableStateBehavior
import pekko.persistence.typed.state.scaladsl.Effect

// #changeEventHandler

object DurableStateChangeEventDocExample {
  // #changeEventHandler
  object ShoppingCart {

    // #changeEventHandler

    final case class State(items: Map[String, Int]) extends CborSerializable {

      def updateItem(itemId: String, quantity: Int): State =
        if (quantity == 0) removeItem(itemId)
        else copy(items = items + (itemId -> quantity))

      def removeItem(itemId: String): State =
        copy(items = items - itemId)
    }

    object State {
      val empty: State = State(items = Map.empty)
    }

    sealed trait Command extends CborSerializable
    final case class UpdateItem(itemId: String, quantity: Int, replyTo: ActorRef[Done]) extends Command
    final case class RemoveItem(itemId: String, replyTo: ActorRef[Done]) extends Command
    final case class DiscardCart(replyTo: ActorRef[Done]) extends Command

    sealed trait ChangeEvent extends CborSerializable
    final case class ItemUpdated(itemId: String, quantity: Int) extends ChangeEvent
    final case class ItemRemoved(itemId: String) extends ChangeEvent
    case object CartRemoved extends ChangeEvent

    val EntityKey: EntityTypeKey[Command] = EntityTypeKey[Command]("ShoppingCart")

    // #changeEventHandler
    val changeEventHandler: ChangeEventHandler[Command, State, ChangeEvent] =
      ChangeEventHandler[Command, State, ChangeEvent](
        updateHandler = (_, _, command) =>
          command match {
            case UpdateItem(itemId, quantity, _) => ItemUpdated(itemId, quantity)
            case RemoveItem(itemId, _)           => ItemRemoved(itemId)
            case DiscardCart(_)                  =>
              throw new IllegalStateException(s"Unexpected command ${command.getClass}")
          },
        deleteHandler = (_, _) => CartRemoved)

    def apply(cartId: String): Behavior[Command] =
      DurableStateBehavior
        .withEnforcedReplies[Command, State](
          PersistenceId(EntityKey.name, cartId),
          State.empty,
          (state, command) =>
            command match {
              case UpdateItem(itemId, quantity, replyTo) =>
                Effect.persist(state.updateItem(itemId, quantity)).thenReply(replyTo)(_ => Done)
              case RemoveItem(itemId, replyTo) =>
                Effect.persist(state.removeItem(itemId)).thenReply(replyTo)(_ => Done)
              case DiscardCart(replyTo) =>
                Effect.delete[State]().thenReply(replyTo)(_ => Done)
            })
        .withChangeEventHandler(changeEventHandler)
  }
  // #changeEventHandler
}
