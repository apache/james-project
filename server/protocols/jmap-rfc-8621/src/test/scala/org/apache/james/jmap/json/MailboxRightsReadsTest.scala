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

import java.time.Duration

import org.apache.james.jmap.mail.{Right, Rights}
import org.apache.james.mailbox.model.MailboxACL.EntryKey
import org.apache.james.mailbox.model.TestId
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsError, JsObject, JsPath, JsSuccess, Json, JsonValidationError}

class MailboxRightsReadsTest extends AnyWordSpec with Matchers {
  private val serializer: MailboxSerializer = new MailboxSerializer(new TestId.Factory)

  "Deserialize Rights" should {
    "read each entry" in {
      serializer.deserializeRights(Json.obj("bob" -> Json.arr("l", "r"), "-alice" -> Json.arr("w"))) should be(
        JsSuccess(Rights(Map(
          EntryKey.deserialize("bob") -> Seq(Right.Lookup, Right.Read),
          EntryKey.deserialize("-alice") -> Seq(Right.Write)))))
    }

    "report the error of each invalid entry" in {
      val result = serializer.deserializeRights(Json.obj("bob" -> Json.arr("l", "xx"), "alice" -> Json.arr("l"), "cedric" -> "l"))

      result.asEither.left.map(_.toMap) should be(Left(Map(
        (JsPath \ "bob")(1) -> Seq(JsonValidationError("Rights must have size 1")),
        (JsPath \ "cedric") -> Seq(JsonValidationError("error.expected.jsarray")))))
    }

    "read invalid entries in a time proportional to their count" in {
      val count = 100000
      val input = JsObject((0 until count).map(i => s"user$i" -> Json.arr("xx")))
      val start = System.nanoTime()

      val result = serializer.deserializeRights(input)

      Duration.ofNanos(System.nanoTime() - start).toSeconds should be < 5L
      result.asEither.left.map(_.size) should be(Left(count))
    }
  }
}
