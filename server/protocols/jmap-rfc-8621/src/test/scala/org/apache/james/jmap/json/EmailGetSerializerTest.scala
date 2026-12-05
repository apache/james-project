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

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsError, Json}

class EmailGetSerializerTest extends AnyWordSpec with Matchers {
  "Deserialize EmailGetRequest" should {
    "report every invalid id in a time proportional to their count" in {
      val count = 100000
      val start = System.nanoTime()

      val result = EmailGetSerializer.deserializeEmailGetRequest(Json.parse(
        s"""{"accountId": "aHR0cHM6Ly93d3cuYmFzZTY0ZW5jb2RlLm9yZy8", "ids": [${Seq.fill(count)("0").mkString(",")}]}"""))

      java.time.Duration.ofNanos(System.nanoTime() - start).toSeconds should be < 5L
      result.asInstanceOf[JsError].errors.count(_._1.toString.startsWith("/ids")) should be(count)
    }
  }
}
