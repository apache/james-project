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

import org.apache.james.jmap.core.JmapRfc8621Configuration.LOCALHOST_CONFIGURATION
import org.apache.james.jmap.json.EmailSetSerializerTest.{SERIALIZER, STRICT_SERIALIZER}
import org.apache.james.jmap.mail.EmailCreationRequest
import org.apache.james.mailbox.model.{TestId, TestMessageId}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsError, JsFalse, JsObject, JsResult, Json}

object EmailSetSerializerTest {
  val SERIALIZER: EmailSetSerializer = new EmailSetSerializer(new TestMessageId.Factory, new TestId.Factory, LOCALHOST_CONFIGURATION)
  val STRICT_SERIALIZER: EmailSetSerializer = new EmailSetSerializer(new TestMessageId.Factory, new TestId.Factory,
    LOCALHOST_CONFIGURATION.copy(tolerateForbiddenHeaderForms = false))
}

class EmailSetSerializerTest extends AnyWordSpec with Matchers {
  private val MAX_MESSAGE_LENGTH: Int = 20 * 1024
  private val invalidEntries: JsObject = JsObject((0 until 10000).map(i => s"k$i" -> JsFalse))

  private def errorMessage(result: JsResult[_]): String = result.asInstanceOf[JsError].errors.flatMap(_._2).map(_.message).mkString

  "Deserialize EmailSetRequest" should {
    "report every invalid keyword in a time proportional to their count" in {
      val count = 100000
      val start = System.nanoTime()

      val result = SERIALIZER.deserializeCreationRequest(Json.parse(
        s"""{"keywords": {${(0 until count).map(i => "\"k" + i + "\": false").mkString(",")}}}"""))

      java.time.Duration.ofNanos(System.nanoTime() - start).toSeconds should be < 5L
      result.asInstanceOf[JsError].errors.count(_._1.toString.startsWith("/keywords/")) should be(count)
    }

    "bound the errors reported for invalid addresses in a specific header" in {
      errorMessage(SERIALIZER.deserializeCreationRequest(Json.parse(
        s"""{"mailboxIds":{"1":true},"header:To:asAddresses":[${Seq.fill(10000)("{}").mkString(",")}]}"""))).length should be < MAX_MESSAGE_LENGTH
    }

    "bound the errors reported for a reset of the keywords" in {
      errorMessage(SERIALIZER.deserializeEmailSetUpdate(Json.obj("keywords" -> invalidEntries))).length should be < MAX_MESSAGE_LENGTH
    }

    "bound the errors reported for a reset of the mailboxIds" in {
      errorMessage(SERIALIZER.deserializeEmailSetUpdate(Json.obj("mailboxIds" -> invalidEntries))).length should be < MAX_MESSAGE_LENGTH
    }

    "accept forbidden header forms legacy clients can use when tolerated" in {
      List("header:To:asText", "header:Received:asText", "header:List-Post:asText").foreach(property => {
        val request = Json.parse(s"""{"mailboxIds":{"1":true},"$property":"value"}""")
        SERIALIZER.deserializeCreationRequest(request).isSuccess shouldBe true
        STRICT_SERIALIZER.deserializeCreationRequest(request).isError shouldBe true
      })
    }

    "reject the forbidden header forms legacy clients can not use" in {
      List("header:To:asMessageIds", "header:Date:asURLs").foreach(property => {
        val request = Json.parse(s"""{"mailboxIds":{"1":true},"$property":["value"]}""")
        SERIALIZER.deserializeCreationRequest(request).isError shouldBe true
        STRICT_SERIALIZER.deserializeCreationRequest(request).isError shouldBe true
      })
    }

    "Request should be success" in {
      val jsResult: JsResult[EmailCreationRequest] = SERIALIZER.deserializeCreationRequest(
        Json.parse(
          """{
            |    "mailboxIds": {
            |        "1": true
            |    },
            |    "keywords": {
            |        "$draft": true,
            |        "$seen": true
            |    },
            |    "subject": "draft 1",
            |    "from": [
            |        {
            |            "name": "Van Tung TRAN",
            |            "email": "vttran@linagora.com"
            |        }
            |    ],
            |    "to": [
            |        {
            |            "name": null,
            |            "email": "bt"
            |        }
            |    ],
            |    "cc": [],
            |    "bcc": [],
            |    "replyTo": [
            |        {
            |            "name": null,
            |            "email": "vttran@linagora.com"
            |        }
            |    ],
            |    "htmlBody": [
            |        {
            |            "partId": "951c3960-d139-11ee-843e-b70023541167",
            |            "type": "text/html"
            |        }
            |    ],
            |    "bodyValues": {
            |        "951c3960-d139-11ee-843e-b70023541167": {
            |            "value": "<div><br>xin chao</div>",
            |            "isEncodingProblem": false,
            |            "isTruncated": false
            |        }
            |    },
            |    "header:User-Agent:asText": "Team-Mail/0.11.3 Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"
            |}""".stripMargin))

      assert(jsResult.isSuccess)
    }

    "accept a specific header name made of printable US-ASCII characters" in {
      SERIALIZER.deserializeCreationRequest(Json.parse(
        """{"mailboxIds":{"1":true},"header:X-My_Header.1!~:asText":"value"}""")).isSuccess shouldBe true
    }

    "reject a specific header name holding CR LF" in {
      SERIALIZER.deserializeCreationRequest(Json.parse(
        """{"mailboxIds":{"1":true},"header:X-A\r\nX-Injected:asText":"forged"}""")).isError shouldBe true
    }

    "reject a specific header name holding a space" in {
      SERIALIZER.deserializeCreationRequest(Json.parse(
        """{"mailboxIds":{"1":true},"header:X A:asText":"value"}""")).isError shouldBe true
    }

    "reject a specific header name holding a non ASCII character" in {
      SERIALIZER.deserializeCreationRequest(Json.parse(
        """{"mailboxIds":{"1":true},"header:X-\u00e9:asText":"value"}""")).isError shouldBe true
    }

    "reject an empty specific header name" in {
      SERIALIZER.deserializeCreationRequest(Json.parse(
        """{"mailboxIds":{"1":true},"header::asText":"value"}""")).isError shouldBe true
    }

    "reject a body part header name holding CR LF" in {
      SERIALIZER.deserializeCreationRequest(Json.parse(
        """{"mailboxIds":{"1":true},"bodyValues":{"a":{"value":"hi"}},
          |"textBody":[{"partId":"a","type":"text/plain","header:X-A\r\nX-Injected":" v"}]}""".stripMargin)).isError shouldBe true
    }

    "reject message ids holding a line break" in {
      List("messageId", "inReplyTo", "references", "header:X-Ids:asMessageIds", "header:X-Ids:asMessageIds:all").foreach(property =>
        withClue(property) {
          SERIALIZER.deserializeCreationRequest(Json.parse(
            s"""{"mailboxIds":{"1":true},"$property":["a@b.c\\nX-Injected: forged"]}""")).isError shouldBe true
        })
    }

    "reject URLs holding a line break" in {
      List("header:X-Url:asURLs", "header:X-Url:asURLs:all").foreach(property =>
        withClue(property) {
          SERIALIZER.deserializeCreationRequest(Json.parse(
            s"""{"mailboxIds":{"1":true},"$property":["http://a.b\\r\\nX-Injected: forged"]}""")).isError shouldBe true
        })
    }

    "accept regular message ids and URLs" in {
      SERIALIZER.deserializeCreationRequest(Json.parse(
        """{"mailboxIds":{"1":true},"messageId":["a@b.c"],"header:X-Url:asURLs":["http://a.b"]}""")).isSuccess shouldBe true
    }
  }
}
