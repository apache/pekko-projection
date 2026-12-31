/*
 * SPDX-License-Identifier: CC0-1.0
 *
 * Derived from an Akka sample by Lightbend, which was released under CC0 1.0 (public domain).
 */

package shopping.analytics

import scala.util.control.NonFatal

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.scaladsl.Behaviors
import pekko.management.cluster.bootstrap.ClusterBootstrap
import pekko.management.scaladsl.PekkoManagement

import org.slf4j.LoggerFactory

object Main {

  val logger = LoggerFactory.getLogger("shopping.analytics.Main")

  def main(args: Array[String]): Unit = {
    val system =
      ActorSystem[Nothing](Behaviors.empty, "shopping-analytics-service")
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

    ShoppingCartEventConsumer.updateConsumerFilter(
      system,
      excludeTags = Set("small"),
      includeTags = Set("medium", "large"))

    ShoppingCartEventConsumer.init(system)
  }

}
