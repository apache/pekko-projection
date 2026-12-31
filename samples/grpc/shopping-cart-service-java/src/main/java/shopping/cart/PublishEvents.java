/*
 * SPDX-License-Identifier: CC0-1.0
 *
 * Derived from an Akka sample by Lightbend, which was released under CC0 1.0 (public domain).
 */

package shopping.cart;

//#eventProducerService
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.persistence.query.typed.EventEnvelope;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.projection.grpc.producer.EventProducerSettings;
import org.apache.pekko.projection.grpc.producer.javadsl.EventProducer;
import org.apache.pekko.projection.grpc.producer.javadsl.EventProducerSource;
import org.apache.pekko.projection.grpc.producer.javadsl.Transformation;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

public class PublishEvents {

  public static Function<HttpRequest, CompletionStage<HttpResponse>> eventProducerService(ActorSystem<?> system) {
    Transformation transformation =
        Transformation.empty()
            .registerAsyncEnvelopeMapper(ShoppingCart.ItemUpdated.class, envelope -> CompletableFuture.completedFuture(Optional.of(transformItemQuantityAdjusted(envelope))))
            .registerAsyncEnvelopeMapper(ShoppingCart.CheckedOut.class, envelope -> CompletableFuture.completedFuture(Optional.of(transformCheckedOut(envelope))));

    //#withProducerFilter
    EventProducerSource eventProducerSource = new EventProducerSource(
        "ShoppingCart",
        "cart",
        transformation,
        EventProducerSettings.apply(system)
    //#eventProducerService
    )
    .withProducerFilter(envelope -> {
      Set<String> tags = envelope.getTags();
      return tags.contains(ShoppingCart.MEDIUM_QUANTITY_TAG) ||
          tags.contains(ShoppingCart.LARGE_QUANTITY_TAG);
    });
    //#withProducerFilter

    /* for doc snippet to render the ); at the right place
    //#eventProducerService
    );
    //#eventProducerService
    */
    //#eventProducerService

    return EventProducer.grpcServiceHandler(system, eventProducerSource);
  }
  //#eventProducerService

  //#transformItemUpdated
  private static shopping.cart.proto.ItemQuantityAdjusted transformItemQuantityAdjusted(EventEnvelope<ShoppingCart.ItemUpdated> envelope) {
    var itemUpdated = envelope.event();
    return shopping.cart.proto.ItemQuantityAdjusted.newBuilder()
        .setCartId(PersistenceId.extractEntityId(envelope.persistenceId()))
        .setItemId(itemUpdated.itemId)
        .setQuantity(itemUpdated.quantity)
        .build();
  }
  //#transformItemUpdated

  private static shopping.cart.proto.CheckedOut transformCheckedOut(EventEnvelope<ShoppingCart.CheckedOut> envelope) {
    return shopping.cart.proto.CheckedOut.newBuilder()
        .setCartId(PersistenceId.extractEntityId(envelope.persistenceId()))
        .build();
  }
//#eventProducerService
}
//#eventProducerService
