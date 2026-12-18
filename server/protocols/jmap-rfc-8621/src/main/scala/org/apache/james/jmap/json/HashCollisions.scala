/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 *   http://www.apache.org/licenses/LICENSE-2.0                 *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ****************************************************************/

package org.apache.james.jmap.json

import java.util
import java.util.Locale

import play.api.libs.json.{JsArray, JsObject, JsString, JsValue}

import scala.collection.mutable

/**
 * Immutable Scala maps and sets look for a key through all the ones sharing its hash code. The strings of a request end up
 * as keys of many of them (resolution of references, maps, sets of properties...): bounding how many distinct ones share
 * a hash code keeps the processing of a request proportional to its size.
 *
 * Keys whose hash code does not follow the one of the string they are read from need to be checked on their own.
 */
object HashCollisions {
  /**
   * Distinct keys sharing a hash code: three is already unexpected amongst a million of random strings, and identifiers
   * only differing by a few characters share theirs by small groups.
   */
  val MAX_COLLISIONS: Int = 32
  val ERROR_MESSAGE: String = s"More than $MAX_COLLISIONS distinct keys share the same hash code"

  // Below, the collisions of strings are harmless whatever their count: usual requests are only walked through
  private val MIN_STRINGS: Int = 1000

  def areTooMany(json: JsValue): Boolean =
    hasAtLeast(json, MIN_STRINGS) && {
      val strings: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
      foreachString(json)(strings.addOne)
      // Some keys, like keywords and usernames, are lower cased
      areTooMany(strings, identity) || areTooMany(strings, _.toLowerCase(Locale.US))
    }

  def areTooMany(keys: Iterable[Any]): Boolean =
    keys.sizeIs > MAX_COLLISIONS && areTooMany(mutable.ArrayBuffer.from(keys), identity[Any])

  private def areTooMany[T](values: mutable.ArrayBuffer[T], toKey: T => T): Boolean = {
    val hashCodes: Array[Int] = new Array[Int](values.size)
    var index = 0
    while (index < hashCodes.length) {
      hashCodes(index) = toKey(values(index)).hashCode
      index += 1
    }
    val repeatedHashCodes: util.Set[Integer] = repeated(hashCodes)

    !repeatedHashCodes.isEmpty && {
      val distinctKeys: util.Map[Integer, List[T]] = new util.HashMap()
      values.iterator
        .map(toKey)
        .filter(key => repeatedHashCodes.contains(key.hashCode))
        .exists(key => {
          val known = distinctKeys.getOrDefault(key.hashCode, Nil)
          !known.contains(key) && {
            distinctKeys.put(key.hashCode, key :: known)
            known.size >= MAX_COLLISIONS
          }
        })
    }
  }

  /** Hash codes found more than MAX_COLLISIONS times, the same key being possibly there several times. */
  private def repeated(hashCodes: Array[Int]): util.Set[Integer] = {
    util.Arrays.sort(hashCodes)
    val result: util.Set[Integer] = new util.HashSet()
    var index = MAX_COLLISIONS
    while (index < hashCodes.length) {
      if (hashCodes(index) == hashCodes(index - MAX_COLLISIONS)) {
        result.add(hashCodes(index))
      }
      index += 1
    }
    result
  }

  private def hasAtLeast(json: JsValue, count: Int): Boolean = {
    var remaining = count

    def walk(value: JsValue): Unit = value match {
      case JsObject(entries) =>
        remaining -= entries.size
        val values = entries.valuesIterator
        while (remaining > 0 && values.hasNext) {
          walk(values.next())
        }
      case JsArray(elements) =>
        val values = elements.iterator
        while (remaining > 0 && values.hasNext) {
          walk(values.next())
        }
      case _: JsString => remaining -= 1
      case _ =>
    }

    walk(json)
    remaining <= 0
  }

  private def foreachString(json: JsValue)(consumer: String => Unit): Unit = json match {
    case JsObject(entries) => entries.foreach { case (key, value) =>
      consumer(key)
      foreachString(value)(consumer)
    }
    case JsArray(elements) => elements.foreach(foreachString(_)(consumer))
    case JsString(value) => consumer(value)
    case _ =>
  }
}
