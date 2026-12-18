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

import java.lang.management.ManagementFactory

import com.sun.management.ThreadMXBean
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{Json, Writes}

class MapWritesTest extends AnyWordSpec with Matchers {
  private val threads: ThreadMXBean = ManagementFactory.getThreadMXBean.asInstanceOf[ThreadMXBean]

  private def allocatedBytes(operation: => Any): Long = {
    val before = threads.getCurrentThreadAllocatedBytes
    operation
    threads.getCurrentThreadAllocatedBytes - before
  }

  "mapWrites" should {
    "write each entry" in {
      mapWrites[Int, String](_.toString, Writes.StringWrites).writes(Map(1 -> "a", 2 -> "b")) should be(Json.obj("1" -> "a", "2" -> "b"))
    }

    "allocate memory proportionally to the count of entries" in {
      val writes = mapWrites[Int, String](_.toString, Writes.StringWrites)
      def entries(count: Int): Map[Int, String] = (0 until count).map(i => i -> "value").toMap
      val (small, large) = (entries(2000), entries(4000))
      writes.writes(small)

      // Copying the entries already written for each entry multiplies it by 4
      allocatedBytes(writes.writes(large)) should be < 3 * allocatedBytes(writes.writes(small))
    }
  }
}
