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

package jdocs.state;

import java.util.HashMap;
import java.util.Map;
import org.apache.pekko.Done;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
// #changeEventHandler
import org.apache.pekko.persistence.typed.state.javadsl.ChangeEventHandler;
import org.apache.pekko.persistence.typed.state.javadsl.CommandHandlerWithReply;
import org.apache.pekko.persistence.typed.state.javadsl.DurableStateBehaviorWithEnforcedReplies;

// #changeEventHandler

public interface DurableStateChangeEventDocExample {

  // #changeEventHandler
  class ShoppingCart
      extends DurableStateBehaviorWithEnforcedReplies<ShoppingCart.Command, ShoppingCart.State> {
    // #changeEventHandler

    public record State(Map<String, Integer> items) implements CborSerializable {
      public State {
        items = Map.copyOf(items);
      }

      State updateItem(String itemId, int quantity) {
        if (quantity == 0) return removeItem(itemId);
        Map<String, Integer> newItems = new HashMap<>(items);
        newItems.put(itemId, quantity);
        return new State(newItems);
      }

      State removeItem(String itemId) {
        Map<String, Integer> newItems = new HashMap<>(items);
        newItems.remove(itemId);
        return new State(newItems);
      }
    }

    public interface Command extends CborSerializable {}

    public record UpdateItem(String itemId, int quantity, ActorRef<Done> replyTo)
        implements Command {}

    public record RemoveItem(String itemId, ActorRef<Done> replyTo) implements Command {}

    public record DiscardCart(ActorRef<Done> replyTo) implements Command {}

    public interface ChangeEvent extends CborSerializable {}

    public record ItemUpdated(String itemId, int quantity) implements ChangeEvent {}

    public record ItemRemoved(String itemId) implements ChangeEvent {}

    public record CartRemoved() implements ChangeEvent {}

    public static final EntityTypeKey<Command> ENTITY_TYPE_KEY =
        EntityTypeKey.create(Command.class, "ShoppingCart");

    public static Behavior<Command> create(String cartId) {
      return new ShoppingCart(cartId);
    }

    private ShoppingCart(String cartId) {
      super(PersistenceId.of(ENTITY_TYPE_KEY.name(), cartId));
    }

    @Override
    public State emptyState() {
      return new State(Map.of());
    }

    // #changeEventHandler

    @Override
    public ChangeEventHandler<Command, State, ChangeEvent> changeEventHandler() {
      return new ChangeEventHandler<>() {
        @Override
        public ChangeEvent updateHandler(State previousState, State newState, Command command) {
          if (command instanceof UpdateItem updateItem) {
            return new ItemUpdated(updateItem.itemId(), updateItem.quantity());
          } else if (command instanceof RemoveItem removeItem) {
            return new ItemRemoved(removeItem.itemId());
          } else {
            throw new IllegalStateException("Unexpected command " + command.getClass());
          }
        }

        @Override
        public ChangeEvent deleteHandler(State previousState, Command command) {
          return new CartRemoved();
        }
      };
    }

    @Override
    public CommandHandlerWithReply<Command, State> commandHandler() {
      return newCommandHandlerWithReplyBuilder()
          .forAnyState()
          .onCommand(
              UpdateItem.class,
              (state, cmd) ->
                  Effect()
                      .persist(state.updateItem(cmd.itemId(), cmd.quantity()))
                      .thenReply(cmd.replyTo(), updatedCart -> Done.getInstance()))
          .onCommand(
              RemoveItem.class,
              (state, cmd) ->
                  Effect()
                      .persist(state.removeItem(cmd.itemId()))
                      .thenReply(cmd.replyTo(), updatedCart -> Done.getInstance()))
          .onCommand(
              DiscardCart.class,
              (state, cmd) ->
                  Effect().delete().thenReply(cmd.replyTo(), deletedCart -> Done.getInstance()))
          .build();
    }
  }
  // #changeEventHandler
}
