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

import eu.timepit.refined.auto._
import org.apache.james.jmap.core.CapabilityIdentifier.{CapabilityIdentifier, JMAP_CORE}
import org.apache.james.jmap.core.Invocation.{Arguments, MethodName}
import org.apache.james.jmap.core.JmapRfc8621Configuration.LOCALHOST_CONFIGURATION
import org.apache.james.jmap.core.{Invocation, JmapRfc8621Configuration, MaxObjectsInSet, UnsignedInt}
import org.apache.james.jmap.json.ResponseSerializer
import org.apache.james.jmap.method.{CoreEchoMethod, InvocationWithContext, Method}
import org.apache.james.mailbox.MailboxSession
import org.mockito.Mockito.mock
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsArray, JsObject, JsTrue, JsValue, Json}
import reactor.core.scala.publisher.SFlux

class JMAPApiMaxKeysTest extends AnyWordSpec with Matchers {
  private val MAX_KEYS: Int = JmapRfc8621Configuration.REQUEST_OBJECT_MAX_KEYS_DEFAULT

  private val setMethod: CoreEchoMethod = new CoreEchoMethod {
    override val methodName: MethodName = MethodName("Test/set")
  }

  // Its response holds a larger object than the ones accepted from a client
  private val getMethod: CoreEchoMethod = new CoreEchoMethod {
    override val methodName: MethodName = MethodName("Test/get")

    override def process(capabilities: Set[CapabilityIdentifier], invocation: InvocationWithContext, mailboxSession: MailboxSession): SFlux[InvocationWithContext] =
      SFlux.just(invocation.copy(invocation = Invocation(methodName, Arguments(Json.obj("large" -> objectOf(MAX_KEYS + 1))), invocation.invocation.methodCallId)))
  }

  "The objects of the arguments of a method call" should {
    "be accepted with the maximum number of keys" in {
      val call = Json.arr("Core/echo", Json.obj("list" -> Json.arr(objectOf(MAX_KEYS), objectOf(MAX_KEYS))), "c1")

      process(LOCALHOST_CONFIGURATION, call) should equal(Seq(call))
    }

    "be rejected with more keys at any depth, without failing the other calls" in {
      val oversized = Json.arr("Core/echo", Json.obj("list" -> Json.arr(Json.obj("nested" -> objectOf(MAX_KEYS + 1)))), "c1")
      val other = Json.arr("Core/echo", Json.obj("arg" -> "value"), "c2")

      process(LOCALHOST_CONFIGURATION, oversized, other) should equal(Seq(tooManyKeys(MAX_KEYS, "c1"), other))
    }

    "be rejected when they come from a result reference" in {
      val reference = Json.obj("resultOf" -> "c1", "name" -> "Test/get", "path" -> "/large")

      process(LOCALHOST_CONFIGURATION, Json.arr("Test/get", Json.obj(), "c1"), Json.arr("Core/echo", Json.obj("#arg" -> reference), "c2"))(1) should equal(
        tooManyKeys(MAX_KEYS, "c2"))
    }

    "keep the error on the number of objects of a set call" in {
      process(LOCALHOST_CONFIGURATION, Json.arr("Test/set", Json.obj("create" -> objectOf(MAX_KEYS + 1)), "c1")) should equal(
        Seq(tooLarge("Too many items in a set request. Got 1025 items instead of maximum 500.", "c1")))
    }

    "follow the configured maximum" in {
      val configuration = LOCALHOST_CONFIGURATION.copy(requestObjectMaxKeys = 2 * MAX_KEYS)
      val accepted = Json.arr("Core/echo", objectOf(2 * MAX_KEYS), "c1")

      process(configuration, accepted, Json.arr("Core/echo", objectOf(2 * MAX_KEYS + 1), "c2")) should equal(
        Seq(accepted, tooManyKeys(2 * MAX_KEYS, "c2")))
    }

    "follow a higher maximum number of objects to set" in {
      val maximum = 2 * MAX_KEYS
      val configuration = LOCALHOST_CONFIGURATION.copy(maxObjectsInSet = MaxObjectsInSet(UnsignedInt.liftOrThrow(maximum)))
      val accepted = Json.arr("Test/set", Json.obj("create" -> objectOf(maximum)), "c1")

      process(configuration, accepted, Json.arr("Core/echo", objectOf(maximum + 1), "c2")) should equal(Seq(accepted, tooManyKeys(maximum, "c2")))
    }
  }

  "The arrays of the arguments of a method call" should {
    "be accepted with more elements" in {
      val call = Json.arr("Core/echo", Json.obj("inMailboxOtherThan" -> (0 to 2 * MAX_KEYS).map(_.toString)), "c1")

      process(LOCALHOST_CONFIGURATION, call) should equal(Seq(call))
    }
  }

  private def objectOf(size: Int): JsObject = JsObject((0 until size).map(i => s"key$i" -> JsTrue))

  private def tooManyKeys(maximum: Int, callId: String): JsArray =
    tooLarge(s"An object of the arguments has more than $maximum keys, or more than 32 keys sharing a hash code", callId)

  private def tooLarge(description: String, callId: String): JsArray =
    Json.arr("error", Json.obj("type" -> "requestTooLarge", "description" -> description), callId)

  private def process(configuration: JmapRfc8621Configuration, calls: JsArray*): Seq[JsValue] = {
    val api = new JMAPApi(Set[Method](new CoreEchoMethod, setMethod, getMethod), Set[CapabilityIdentifier](JMAP_CORE), configuration)
    val request = ResponseSerializer.deserializeRequestObject(Json.obj("using" -> Json.arr(JMAP_CORE.value), "methodCalls" -> calls)).get
    (ResponseSerializer.serialize(api.process(request, mock(classOf[MailboxSession])).block()) \ "methodResponses").as[Seq[JsValue]]
  }
}
