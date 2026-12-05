/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.projection.grpc.internal

import scala.annotation.tailrec

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.persistence.query.typed.EventEnvelope

/** INTERNAL API */
@InternalApi private[grpc] object TopicFilter {
  def validate(expression: String): Unit = {
    val _ = checkedWildcardLevels(expression)
  }

  def apply(expression: String, tagPrefix: String): EventEnvelope[?] => Boolean = {
    if (expression == "#") {
      // A lone wildcard includes events even when they do not have topic tags.
      _ => true
    } else {
      checkedWildcardLevels(expression) match {
        case None =>
          val tag = tagPrefix + expression
          _.tags.contains(tag)
        case Some(levels) =>
          val topicStart = tagPrefix.length
          envelope =>
            envelope.tags.iterator.exists { tag =>
              tag.length > topicStart && tag.startsWith(tagPrefix) && matchesLevels(levels, tag, topicStart)
            }
      }
    }
  }

  private def checkedWildcardLevels(expression: String): Option[Array[String]] = {
    require(expression != null && expression.nonEmpty, "A topic expression must not be empty.")
    if (expression.indexOf('+') < 0 && expression.indexOf('#') < 0) None
    else {
      // Keep empty levels, including trailing ones. They are part of the topic.
      val levels = expression.split("/", -1)
      levels.iterator.zipWithIndex.foreach {
        case (level, index) =>
          require(
            level.indexOf('+') < 0 || level == "+",
            s"Single-level wildcard '+' must occupy a whole level in topic expression [$expression].")
          require(
            level.indexOf('#') < 0 || (level == "#" && index == levels.length - 1),
            s"Multi-level wildcard '#' must occupy the final level in topic expression [$expression].")
      }
      Some(levels)
    }
  }

  private def matchesLevels(levels: Array[String], tag: String, topicStart: Int): Boolean = {
    @tailrec
    def loop(level: Int, start: Int): Boolean = {
      val token = levels(level)
      if (token == "#") true
      else {
        val separator = tag.indexOf('/', start)
        val end = if (separator == -1) tag.length else separator
        val matches = token == "+" || (end - start == token.length && tag.regionMatches(start, token, 0, token.length))
        val next = level + 1
        if (!matches) false
        else if (separator == -1)
          next == levels.length || levels(next) == "#" // A final '#' can match zero additional levels.
        else
          next < levels.length && loop(next, separator + 1)
      }
    }

    loop(0, topicStart)
  }
}
