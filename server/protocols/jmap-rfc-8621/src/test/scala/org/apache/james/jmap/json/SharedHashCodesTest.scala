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

import java.util.UUID

import org.apache.james.jmap.api.change.TypeStateFactory
import org.apache.james.jmap.api.model.TypeName
import org.apache.james.jmap.core.CapabilityIdentifier.{CapabilityIdentifier, JMAP_CORE}
import org.apache.james.jmap.core.JmapRfc8621Configuration.LOCALHOST_CONFIGURATION
import org.apache.james.jmap.json.SharedHashCodes.MAX_KEYS_PER_HASH_CODE
import org.apache.james.jmap.method.CoreEchoMethod
import org.apache.james.jmap.routes.JMAPApi
import org.apache.james.mailbox.MailboxSession
import org.apache.james.mailbox.model.{TestId, TestMessageId}
import org.mockito.Mockito.mock
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsArray, JsNull, JsObject, JsResult, JsString, JsTrue, JsValue, Json}

import scala.jdk.CollectionConverters._

object SharedHashCodesTest {
  private val TOO_MANY: Int = MAX_KEYS_PER_HASH_CODE + 1

  // "Aa" and "BB" share their hash code, hence so do all their combinations of a given length
  private def sharingHashCode(count: Int, first: String = "Aa", second: String = "BB"): Seq[String] = (0 until count)
    .map(i => (0 until 16).map(bit => if ((i >> bit & 1) == 0) first else second).mkString)

  // So do "ab" and "c$", whereas changing the case of some characters makes the hash codes differ
  private def sharingHashCodeOnceLowerCased(count: Int): Seq[String] = sharingHashCode(count, "ab", "c$").zipWithIndex
    .map { case (string, index) => (0 until 16).map(bit => if ((index >> bit & 1) == 0) "x" else "X").mkString + string }

  // The hash code of a Long is the one of the exclusive or of its halves
  private def longsSharingHashCode(count: Int): Seq[Long] = (1L to count).map(i => i << 32 | i)

  private def usual(count: Int): Seq[String] = (0 until count).map(i => UUID.nameUUIDFromBytes(i.toString.getBytes).toString)

  private def keys(strings: Seq[String]): JsObject = JsObject(strings.map(_ -> JsTrue))

  private def values(strings: Seq[String]): JsArray = JsArray(strings.map(JsString(_)))
}

class SharedHashCodesTest extends AnyWordSpec with Matchers {
  import SharedHashCodesTest._

  private val emailSetSerializer: EmailSetSerializer = new EmailSetSerializer(new TestMessageId.Factory, new TestId.Factory, LOCALHOST_CONFIGURATION)
  private val emailQuerySerializer: EmailQuerySerializer = new EmailQuerySerializer(new TestId.Factory)
  private val mailboxSerializer: MailboxSerializer = new MailboxSerializer(new TestId.Factory)

  private val pushSubscriptionSerializer: PushSubscriptionSerializer = new PushSubscriptionSerializer(new TypeStateFactory(Set.empty[TypeName].asJava))

  "Method call arguments" should {
    "be rejected when many keys share a hash code, without failing the other calls" in {
      val other = echo(Json.obj("a" -> "b"), "c2")

      process(echo(Json.obj("list" -> Json.arr(keys(sharingHashCode(TOO_MANY)))), "c1"), other) should equal(Seq(tooManyKeysPerHashCode("c1"), other))
    }

    "be accepted when many values share a hash code" in {
      val call = echo(Json.obj("references" -> values(sharingHashCode(TOO_MANY))), "c1")

      process(call) should equal(Seq(call))
    }

    "be accepted when a few keys share a hash code" in {
      val call = echo(keys(sharingHashCode(MAX_KEYS_PER_HASH_CODE) ++ usual(400)), "c1")

      process(call) should equal(Seq(call))
    }

    "be accepted when a key is repeated many times" in {
      val call = echo(Json.obj("list" -> Seq.fill(2000)(keys(Seq("id")))), "c1")

      process(call) should equal(Seq(call))
    }

    "be rejected when many arguments share a hash code once their result reference is resolved" in {
      // Leading null characters do not change the hash code of a string, unlike the one of the prefixed string
      val references = JsObject((0 until TOO_MANY).map(i => "#" + "\u0000" * i + "name" -> reference("c1", "/a")))
      val first = echo(Json.obj("a" -> true), "c1")

      process(first, echo(Json.obj("nested" -> references), "c2")) should equal(Seq(first, tooManyKeysPerHashCode("c2")))
    }
  }

  "Request deserialization" should {
    "reject many created ids sharing a hash code" in {
      deserializeRequest(createdIds = sharingHashCode(TOO_MANY)).isError should be(true)
    }

    "accept many usual created ids" in {
      deserializeRequest(createdIds = usual(60000)).isSuccess should be(true)
    }

    "reject many capabilities sharing a hash code" in {
      deserializeRequest(capabilities = sharingHashCode(TOO_MANY).map("urn:" + _)).isError should be(true)
    }
  }

  "Email/set deserialization" should {
    "reject many mailbox ids sharing a hash code" in {
      deserializeCreation("mailboxIds" -> keys(longsSharingHashCode(TOO_MANY).map(_.toString))).isError should be(true)
    }

    "reject many keywords sharing a hash code once lower cased" in {
      deserializeCreation("mailboxIds" -> keys(Seq("1")), "keywords" -> keys(sharingHashCodeOnceLowerCased(TOO_MANY))).isError should be(true)
    }

    "accept many usual mailbox ids and keywords" in {
      deserializeCreation("mailboxIds" -> keys((1 to 10000).map(_.toString)), "keywords" -> keys(usual(10000))).isSuccess should be(true)
    }

    "reject many patched mailbox ids sharing a hash code" in {
      emailSetSerializer.deserializeEmailSetUpdate(keys(longsSharingHashCode(TOO_MANY).map(id => s"mailboxIds/$id"))).isError should be(true)
    }

    "reject many patched keywords sharing a hash code" in {
      emailSetSerializer.deserializeEmailSetUpdate(keys(sharingHashCodeOnceLowerCased(TOO_MANY).map("keywords/" + _))).isError should be(true)
    }
  }

  "Email/get deserialization" should {
    "reject many properties sharing a hash code" in {
      val properties = values(sharingHashCode(TOO_MANY))

      EmailGetSerializer.deserializeEmailGetRequest(Json.obj("accountId" -> "aHR0", "properties" -> properties)).isError should be(true)
      EmailGetSerializer.deserializeEmailGetRequest(Json.obj("accountId" -> "aHR0", "bodyProperties" -> properties)).isError should be(true)
    }
  }

  "Deserialization of the other get requests" should {
    "reject many properties sharing a hash code" in {
      val request = Json.obj("accountId" -> "aHR0", "ids" -> JsNull, "properties" -> values(sharingHashCode(TOO_MANY)))

      Seq[JsValue => JsResult[_]](
          mailboxSerializer.deserializeMailboxGetRequest(_),
          IdentitySerializer.deserialize(_),
          VacationSerializer.deserializeVacationResponseGetRequest(_),
          QuotaSerializer.deserializeQuotaGetRequest(_),
          DelegationSerializer.deserializeDelegateGetRequest(_),
          DelegationSerializer.deserializeDelegatedAccountGetRequest(_),
          pushSubscriptionSerializer.deserializePushSubscriptionGetRequest(_))
        .map(deserialize => (deserialize(request).isError, deserialize(request + ("properties" -> values(Seq("id")))).isSuccess))
        .distinct should equal(Seq((true, true)))
    }
  }

  "Email/query deserialization" should {
    "reject many excluded mailbox ids sharing a hash code" in {
      deserializeFilter(Json.obj("inMailboxOtherThan" -> values(longsSharingHashCode(TOO_MANY).map(_.toString)))).isError should be(true)
    }

    "reject many mailbox ids of nested conditions sharing a hash code" in {
      deserializeFilter(Json.obj("operator" -> "OR",
        "conditions" -> longsSharingHashCode(TOO_MANY).map(id => Json.obj("inMailbox" -> id.toString)))).isError should be(true)
    }

    "accept many usual mailbox ids" in {
      deserializeFilter(Json.obj("inMailboxOtherThan" -> values((1 to 10000).map(_.toString)))).isSuccess should be(true)
    }
  }

  "Set deserialization" should {
    "reject many elements sharing a hash code" in {
      accumulatingSetReads[Long].reads(Json.toJson(longsSharingHashCode(TOO_MANY))).isError should be(true)
    }

    "accept many usual elements" in {
      accumulatingSetReads[Long].reads(Json.toJson(1L to 10000L)).map(_.size).asOpt should be(Some(10000))
    }
  }

  "Rights deserialization" should {
    // Leading null characters do not change the hash code of a name, unlike the one of the prefixed string
    "reject many entry keys sharing a hash code" in {
      mailboxSerializer.deserializeRights(rights((0 until TOO_MANY).map(i => "$" + "\u0000" * i + "group"))).isError should be(true)
    }

    "accept many usual entry keys" in {
      mailboxSerializer.deserializeRights(rights(usual(10000))).isSuccess should be(true)
    }
  }

  private def echo(arguments: JsObject, callId: String): JsArray = Json.arr("Core/echo", arguments, callId)

  private def reference(callId: String, path: String): JsObject = Json.obj("resultOf" -> callId, "name" -> "Core/echo", "path" -> path)

  private def tooManyKeysPerHashCode(callId: String): JsArray =
    Json.arr("error", Json.obj(
      "type" -> "requestTooLarge",
      "description" -> "An object of the arguments has more than 1024 keys, or more than 32 keys sharing a hash code"), callId)

  private def process(calls: JsArray*): Seq[JsValue] = {
    val api = new JMAPApi(Set(new CoreEchoMethod), Set[CapabilityIdentifier](JMAP_CORE), LOCALHOST_CONFIGURATION)
    val request = ResponseSerializer.deserializeRequestObject(Json.obj("using" -> Json.arr(JMAP_CORE.value), "methodCalls" -> calls)).get
    (ResponseSerializer.serialize(api.process(request, mock(classOf[MailboxSession])).block()) \ "methodResponses").as[Seq[JsValue]]
  }

  private def deserializeRequest(capabilities: Seq[String] = Seq(JMAP_CORE.value), createdIds: Seq[String] = Seq()): JsResult[_] =
    ResponseSerializer.deserializeRequestObject(Json.obj(
      "using" -> capabilities,
      "methodCalls" -> Json.arr(),
      "createdIds" -> JsObject(createdIds.map(_ -> JsString("id")))))

  private def deserializeCreation(properties: (String, JsObject)*): JsResult[_] =
    emailSetSerializer.deserializeCreationRequest(JsObject(properties))

  private def deserializeFilter(filter: JsObject): JsResult[_] =
    emailQuerySerializer.deserializeEmailQueryRequest(Json.obj("accountId" -> "aHR0", "filter" -> filter))

  private def rights(names: Seq[String]): JsObject = JsObject(names.map(name => name -> Json.arr("r")))
}
