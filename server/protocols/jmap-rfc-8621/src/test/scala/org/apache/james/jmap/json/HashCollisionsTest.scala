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

import org.apache.james.jmap.core.Invocation
import org.apache.james.jmap.core.Invocation.{Arguments, MethodCallId, MethodName}
import org.apache.james.jmap.routes.ProcessingContext
import org.apache.james.mailbox.model.{TestId, TestMessageId}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsArray, JsObject, JsString, JsTrue, JsValue, Json}

object HashCollisionsTest {
  // "Aa" and "BB" share their hash code, hence so do all their combinations of a given length
  private def colliding(count: Int): Seq[String] = (0 until count)
    .map(i => (0 until 16).map(bit => if ((i >> bit & 1) == 0) "Aa" else "BB").mkString)

  private def usual(count: Int): Seq[String] = (0 until count).map(i => UUID.nameUUIDFromBytes(i.toString.getBytes).toString)

  private def keys(strings: Seq[String]): JsObject = JsObject(strings.map(_ -> JsTrue))

  private def echo(argument: JsValue): JsObject = Json.obj(
    "using" -> Json.arr("urn:ietf:params:jmap:core"),
    "methodCalls" -> Json.arr(Json.arr("Core/echo", Json.obj("argument" -> argument), "c1")))

  private def createdIds(strings: Seq[String]): JsObject = Json.obj(
    "using" -> Json.arr("urn:ietf:params:jmap:core"),
    "methodCalls" -> Json.arr(),
    "createdIds" -> JsObject(strings.map(_ -> JsString("id"))))

  private def rights(names: Seq[String]): JsObject = JsObject(names.map(name => name -> Json.arr("r")))
}

class HashCollisionsTest extends AnyWordSpec with Matchers {
  import HashCollisionsTest._

  private val emailSetSerializer: EmailSetSerializer = new EmailSetSerializer(new TestMessageId.Factory, new TestId.Factory)
  private val mailboxSerializer: MailboxSerializer = new MailboxSerializer(new TestId.Factory())

  "Request deserialization" should {
    "reject many created ids sharing a hash code" in {
      ResponseSerializer.deserializeRequestObject(createdIds(colliding(2000))).isError should be(true)
    }

    "reject many keys sharing a hash code, wherever they are" in {
      ResponseSerializer.deserializeRequestObject(echo(Json.arr(keys(colliding(2000))))).isError should be(true)
    }

    "reject many values sharing a hash code" in {
      ResponseSerializer.deserializeRequestObject(echo(JsArray(colliding(2000).map(JsString(_))))).isError should be(true)
    }

    "reject many strings sharing a hash code once lower cased" in {
      // "ab" and "c$" share their hash code, the case of the prefix makes the ones of the original strings differ
      val lowerCased = colliding(2000).map(_.replace("Aa", "ab").replace("BB", "c$"))
      val mixedCase = lowerCased.zipWithIndex.map { case (string, index) => s"${mixCase(index)}$string" }
      HashCollisions.areTooMany(mixedCase) should be(false)

      ResponseSerializer.deserializeRequestObject(echo(keys(mixedCase))).isError should be(true)
    }

    "accept a few strings sharing a hash code" in {
      ResponseSerializer.deserializeRequestObject(echo(keys(colliding(HashCollisions.MAX_COLLISIONS) ++ usual(2000)))).isSuccess should be(true)
    }

    "reject one more string sharing a hash code" in {
      ResponseSerializer.deserializeRequestObject(echo(keys(colliding(HashCollisions.MAX_COLLISIONS + 1) ++ usual(2000)))).isError should be(true)
    }

    "accept many usual strings" in {
      ResponseSerializer.deserializeRequestObject(createdIds(usual(60000))).isSuccess should be(true)
    }

    "accept a string repeated many times" in {
      ResponseSerializer.deserializeRequestObject(echo(JsArray(Seq.fill(2000)(JsString("id"))))).isSuccess should be(true)
    }
  }

  "Email/set deserialization" should {
    // The hash code of a Long is the one of the exclusive or of its halves
    "reject many mailbox ids sharing a hash code" in {
      val ids = (1L to 100L).map(i => (i << 32 | i).toString)
      HashCollisions.areTooMany(ids) should be(false)

      emailSetSerializer.deserializeCreationRequest(Json.obj("mailboxIds" -> keys(ids))).isError should be(true)
    }

    "accept many usual mailbox ids and keywords" in {
      emailSetSerializer.deserializeCreationRequest(Json.obj(
        "mailboxIds" -> keys((1 to 10000).map(_.toString)),
        "keywords" -> keys(usual(10000)))).isSuccess should be(true)
    }

    "reject many patched mailbox ids sharing a hash code" in {
      emailSetSerializer.deserializeEmailSetUpdate(keys((1L to 100L)
        .map(i => s"mailboxIds/${i << 32 | i}"))).isError should be(true)
    }

    "reject many patched keywords sharing a hash code" in {
      emailSetSerializer.deserializeEmailSetUpdate(keys(colliding(100)
        .map(_.replace("Aa", "ab").replace("BB", "c$"))
        .map("keywords/" + _))).isError should be(true)
    }
  }

  "Result reference resolution" should {
    "reject a result holding many strings sharing a hash code" in {
      val result = Invocation(MethodName("Email/get"), Arguments(Json.obj("list" -> colliding(2000))), MethodCallId("c1"))
      val reference = Json.obj("resultOf" -> "c1", "name" -> "Email/get", "path" -> "/list")
      val invocation = Invocation(MethodName("Email/get"), Arguments(Json.obj("#properties" -> reference)), MethodCallId("c2"))

      ProcessingContext(Map.empty, Map.empty).recordInvocation(result)
        .resolveBackReferences(invocation).isLeft should be(true)
    }
  }

  "Set deserialization" should {
    // The hash code of a Long is the one of the exclusive or of its halves
    "reject many elements sharing a hash code" in {
      accumulatingSetReads[Long].reads(Json.toJson((1L to 100L).map(i => i << 32 | i))).isError should be(true)
    }

    "accept many usual elements" in {
      accumulatingSetReads[Long].reads(Json.toJson(1L to 10000L)).map(_.size).asOpt should be(Some(10000))
    }
  }

  "Rights deserialization" should {
    // Leading null characters do not change the hash code of a name, unlike the one of the prefixed string
    "reject many entry keys sharing a hash code" in {
      mailboxSerializer.deserializeRights(rights((0 to 100).map(i => "$" + "\u0000" * i + "group"))).isError should be(true)
    }

    "accept many usual entry keys" in {
      mailboxSerializer.deserializeRights(rights(usual(10000))).isSuccess should be(true)
    }
  }

  private def mixCase(index: Int): String =
    (0 until 11).map(bit => if ((index >> bit & 1) == 0) "x" else "X").mkString
}
