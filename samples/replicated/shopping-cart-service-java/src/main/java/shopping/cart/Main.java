/*
 * SPDX-License-Identifier: CC0-1.0
 *
 * Derived from an Akka sample by Lightbend, which was released under CC0 1.0 (public domain).
 */

package shopping.cart;

import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.japi.function.Function;
import org.apache.pekko.management.cluster.bootstrap.ClusterBootstrap;
import org.apache.pekko.management.javadsl.PekkoManagement;
import org.apache.pekko.projection.grpc.replication.javadsl.Replication;
import com.typesafe.config.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import shopping.cart.proto.ShoppingCartService;

import java.util.concurrent.CompletionStage;

public class Main {

  private static final Logger logger = LoggerFactory.getLogger(Main.class);

  public static void main(String[] args) {
    ActorSystem<Void> system = ActorSystem.create(Behaviors.empty(), "shopping-cart-service");
    try {
      init(system);
    } catch (Exception e) {
      logger.error("Terminating due to initialization failure.", e);
      system.terminate();
    }
  }

  public static void init(ActorSystem<Void> system) {
    PekkoManagement.get(system).start();
    ClusterBootstrap.get(system).start();

    // #single-service-handler
    Replication<ShoppingCart.Command> replicatedShoppingCart = ShoppingCart.init(system);
    // alternatively
    // Replication<ShoppingCart.Command> replicatedShoppingCart = ShoppingCart.initWithProducerFilter(system);
    Function<HttpRequest, CompletionStage<HttpResponse>> replicationService =
        replicatedShoppingCart.createSingleServiceHandler();
    // #single-service-handler

    Config config = system.settings().config();
    String grpcInterface = config.getString("shopping-cart-service.grpc.interface");
    int grpcPort = config.getInt("shopping-cart-service.grpc.port");
    ShoppingCartService grpcService =
        new ShoppingCartServiceImpl(system, replicatedShoppingCart.entityTypeKey());
    ShoppingCartServer.start(grpcInterface, grpcPort, system, grpcService, replicationService);
  }

}
