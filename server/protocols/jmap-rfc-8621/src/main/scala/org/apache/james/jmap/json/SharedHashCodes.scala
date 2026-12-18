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

import play.api.libs.json.JsError

/**
 * Immutable Scala maps and sets compare a key with all the ones having the same hash code. Limiting how many distinct keys
 * share a hash code keeps the cost of these collections proportional to their size.
 *
 * The keys of each object of the arguments of a method call are checked first. Values, and keys whose hash code is not the
 * one of the string they are read from, like ids, are checked when they are gathered in a map or a set.
 */
object SharedHashCodes {
  /**
   * Distinct keys with the same hash code: there are rarely more than three amongst a million of random strings, and
   * identifiers only differing by a few characters share theirs by small groups.
   */
  val MAX_KEYS_PER_HASH_CODE: Int = 32
  val ERROR_MESSAGE: String = s"More than $MAX_KEYS_PER_HASH_CODE distinct keys share the same hash code"

  def findError(keys: Iterable[Any]): Option[JsError] = Option.when(areTooMany(keys))(JsError(ERROR_MESSAGE))

  def areTooMany(keys: Iterable[Any]): Boolean = keys.sizeIs > MAX_KEYS_PER_HASH_CODE && {
    val repeated: Set[Int] = repeatedHashCodes(keys)
    var distinctKeys: Map[Int, Set[Any]] = Map.empty

    repeated.nonEmpty && keys.exists(key => {
      val hashCode = key.hashCode
      repeated.contains(hashCode) && {
        val sameHashCode = distinctKeys.getOrElse(hashCode, Set.empty) + key
        distinctKeys = distinctKeys + (hashCode -> sameHashCode)
        sameHashCode.size > MAX_KEYS_PER_HASH_CODE
      }
    })
  }

  /** Hash codes found more than MAX_KEYS_PER_HASH_CODE times: usually none, or the ones of keys that are themselves repeated */
  private def repeatedHashCodes(keys: Iterable[Any]): Set[Int] = {
    val hashCodes: Array[Int] = keys.iterator.map(_.hashCode).toArray
    util.Arrays.sort(hashCodes)
    (MAX_KEYS_PER_HASH_CODE until hashCodes.length).iterator
      .filter(index => hashCodes(index) == hashCodes(index - MAX_KEYS_PER_HASH_CODE))
      .map(hashCodes(_))
      .toSet
  }
}
