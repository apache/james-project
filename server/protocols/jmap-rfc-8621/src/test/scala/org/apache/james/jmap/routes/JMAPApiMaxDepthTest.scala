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

package org.apache.james.jmap.routes

import org.apache.james.jmap.core.CapabilityIdentifier.{CapabilityIdentifier, JMAP_CORE}
import org.apache.james.jmap.core.JmapRfc8621Configuration.LOCALHOST_CONFIGURATION
import org.apache.james.jmap.json.ResponseSerializer
import org.apache.james.jmap.method.{CoreEchoMethod, Method}
import org.apache.james.mailbox.MailboxSession
import org.mockito.Mockito.mock
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}

class JMAPApiMaxDepthTest extends AnyWordSpec with Matchers {
  private val MAX_DEPTH: Int = JMAPApi.MAX_ARGUMENTS_DEPTH

  "The arguments of a method call" should {
    "be accepted with the maximum depth" in {
      val arrays = echo(Json.obj("nested" -> nestedArrays(MAX_DEPTH - 1)), "c1")
      val objects = echo(nestedObjects(MAX_DEPTH), "c2")

      process(arrays, objects) should equal(Seq(arrays, objects))
    }

    "be rejected when they are deeper, without failing the other calls" in {
      val arrays = echo(Json.obj("nested" -> nestedArrays(MAX_DEPTH)), "c1")
      val objects = echo(nestedObjects(MAX_DEPTH + 1), "c2")
      val other = echo(Json.obj("a" -> "b"), "c3")

      process(arrays, objects, other) should equal(Seq(tooDeep("c1"), tooDeep("c2"), other))
    }

    "be rejected when they are far deeper" in {
      process(echo(Json.obj("nested" -> nestedArrays(100000)), "c1")) should equal(Seq(tooDeep("c1")))
    }

    "be rejected when result references make them deeper" in {
      val first = echo(Json.obj("nested" -> nestedArrays(MAX_DEPTH - 1)), "c1")
      val second = echo(Json.obj("a" -> Json.obj("#nested" -> reference("c1", "/nested"))), "c2")

      process(first, second) should equal(Seq(first, tooDeep("c2")))
    }

    "be rejected once chained result references made them too deep" in {
      val calls = echo(Json.obj("a" -> nestedArrays(10)), "c0") +:
        (1 to 9).map(i => echo(Json.obj("a" -> Json.arr(Json.arr(Json.arr(Json.arr(Json.arr(Json.arr(
          Json.obj("#a" -> reference(s"c${i - 1}", "/a"))))))))), s"c$i"))

      // Each of the calls adds 7 levels to the 11 ones of the first
      process(calls: _*).map(_(0).as[String]).indexOf("error") should equal(8)
    }
  }

  private def nestedArrays(depth: Int): JsValue = (1 until depth).foldLeft(Json.arr())((nested, _) => JsArray(Seq(nested)))

  private def nestedObjects(depth: Int): JsObject = (1 until depth).foldLeft(Json.obj())((nested, _) => Json.obj("a" -> nested))

  private def echo(arguments: JsObject, callId: String): JsArray = Json.arr("Core/echo", arguments, callId)

  private def reference(callId: String, path: String): JsObject = Json.obj("resultOf" -> callId, "name" -> "Core/echo", "path" -> path)

  private def tooDeep(callId: String): JsArray =
    Json.arr("error", Json.obj(
      "type" -> "invalidArguments",
      "description" -> s"The objects and arrays of the arguments are nested over more than $MAX_DEPTH levels"), callId)

  private def process(calls: JsArray*): Seq[JsValue] = {
    val api = new JMAPApi(Set[Method](new CoreEchoMethod), Set[CapabilityIdentifier](JMAP_CORE), LOCALHOST_CONFIGURATION)
    val request = ResponseSerializer.deserializeRequestObject(Json.obj("using" -> Json.arr(JMAP_CORE.value), "methodCalls" -> calls)).get
    (ResponseSerializer.serialize(api.process(request, mock(classOf[MailboxSession])).block()) \ "methodResponses").as[Seq[JsValue]]
  }
}
