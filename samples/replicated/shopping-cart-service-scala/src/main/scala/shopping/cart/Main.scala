/*
 * SPDX-License-Identifier: CC0-1.0
 *
 * Derived from an Akka sample by Lightbend, which was released under CC0 1.0 (public domain).
 */

package shopping.cart

import scala.util.control.NonFatal

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.Behaviors
import pekko.management.cluster.bootstrap.ClusterBootstrap
import pekko.management.scaladsl.PekkoManagement

import org.slf4j.LoggerFactory

object Main {

  val logger = LoggerFactory.getLogger("shopping.cart.Main")

  def main(args: Array[String]): Unit = {
    val system =
      ActorSystem[Nothing](Behaviors.empty, "shopping-cart-service")
    try {
      init(system)
    } catch {
      case NonFatal(e) =>
        logger.error("Terminating due to initialization failure.", e)
        system.terminate()
    }
  }

  def init(system: ActorSystem[?]): Unit = {
    PekkoManagement(system).start()
    ClusterBootstrap(system).start()

    // #single-service-handler
    val replicatedShoppingCart = ShoppingCart.init(system)
    // alternatively
    // val replicatedShoppingCart = ShoppingCart.initWithProducerFilter(system)
    val replicationService = replicatedShoppingCart.createSingleServiceHandler()
    // #single-service-handler

    val grpcInterface = system.settings.config.getString("shopping-cart-service.grpc.interface")
    val grpcPort = system.settings.config.getInt("shopping-cart-service.grpc.port")
    val grpcService = new ShoppingCartServiceImpl(system, replicatedShoppingCart.entityTypeKey)
    ShoppingCartServer.start(grpcInterface, grpcPort, system, grpcService, replicationService)
  }

}
