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

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.time.{ZoneId, ZonedDateTime}

import org.apache.james.jmap.api.model.{Preview, Size}
import org.apache.james.jmap.core.{AccountId, Id, Properties, UTCDate, UuidState}
import org.apache.james.jmap.mail._
import org.apache.james.mailbox.model.{MailboxId, TestId, TestMessageId}
import org.apache.james.mime4j.dom.Message
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.{JsError, JsValue, Json}

object EmailGetSerializerTest {
  private val ZONE: ZoneId = ZoneId.of("UTC")
  private val MESSAGE_ID: TestMessageId = TestMessageId.of(1)
  private val BLOB_ID: BlobId = BlobId.of(MESSAGE_ID).get

  private val MESSAGE: Message = Email.parseStreamAsMime4JMessage(new ByteArrayInputStream(
    """From: Alice <alice@example.com>
      |To: bob@example.com
      |Subject: Report
      |X-Origin: Carol <carol@example.com>
      |MIME-Version: 1.0
      |Content-Type: multipart/mixed; boundary="mixed"
      |
      |--mixed
      |Content-Type: text/html; charset=UTF-8
      |X-Author: Dave <dave@example.com>
      |
      |<b>Hello</b>
      |--mixed
      |Content-Type: application/pdf; name="report.pdf"
      |Content-Disposition: attachment
      |
      |content
      |--mixed--
      |""".stripMargin.replace("\n", "\r\n").getBytes(UTF_8))).get

  private val METADATA: EmailMetadata = EmailMetadata(
    id = MESSAGE_ID,
    blobId = BLOB_ID,
    threadId = ThreadId("thread"),
    keywords = Keywords(Set(Keyword("$seen"))),
    mailboxIds = MailboxIds(List[MailboxId](TestId.of(2))),
    size = Size.sanitizeSize(42),
    receivedAt = UTCDate(ZonedDateTime.of(2026, 3, 12, 8, 30, 0, 0, ZONE)))
  private val BODY_METADATA: EmailBodyMetadata = EmailBodyMetadata(HasAttachment(true), Preview.from("Hello"))

  private def fastView(properties: Properties): EmailFastView =
    EmailFastView(METADATA, EmailHeaders.from(ZONE)(MESSAGE), BODY_METADATA,
      EmailHeaders.extractSpecificHeaders(Some(properties))(ZONE, MESSAGE.getHeader))

  private def fullView(properties: Properties, bodyProperties: Properties): EmailFullView = {
    val bodyStructure = EmailBodyPart.of(Some(bodyProperties), ZONE, BLOB_ID, MESSAGE).get
    EmailFullView(METADATA, EmailHeaders.from(ZONE)(MESSAGE),
      EmailBody(
        bodyStructure = bodyStructure,
        textBody = bodyStructure.textBody,
        htmlBody = bodyStructure.htmlBody,
        attachments = bodyStructure.attachments,
        bodyValues = bodyStructure.htmlBody.map(part => part.partId -> part.bodyContent.get.get).toMap),
      BODY_METADATA,
      EmailHeaders.extractSpecificHeaders(Some(properties))(ZONE, MESSAGE.getHeader))
  }

  private def serialize(view: EmailView, properties: Properties, bodyProperties: Properties = EmailBodyPart.defaultProperties): JsValue =
    EmailGetSerializer.serialize(
      EmailGetResponse(AccountId(Id.validate("account").toOption.get), UuidState.INSTANCE, List(view), EmailNotFound(Set())),
      properties,
      bodyProperties)
}

class EmailGetSerializerTest extends AnyWordSpec with Matchers {
  import EmailGetSerializerTest._

  "Serialize EmailGetResponse" should {
    "only return the requested properties of a fast view" in {
      val properties = Properties.toProperties(Set("id", "keywords", "mailboxIds", "size", "receivedAt", "from", "cc", "subject", "sentAt",
        "messageId", "hasAttachment", "preview", "header:X-Origin:asAddresses", "header:X-Missing"))

      serialize(fastView(properties), properties) should be(Json.parse(
        s"""{
           |  "accountId": "account",
           |  "state": "${UuidState.INSTANCE.value}",
           |  "list": [{
           |    "id": "1",
           |    "keywords": {"$$seen": true},
           |    "mailboxIds": {"2": true},
           |    "size": 42,
           |    "receivedAt": "2026-03-12T08:30:00Z",
           |    "messageId": null,
           |    "cc": null,
           |    "from": [{"name": "Alice", "email": "alice@example.com"}],
           |    "subject": "Report",
           |    "sentAt": null,
           |    "hasAttachment": true,
           |    "preview": "Hello",
           |    "header:X-Origin:asAddresses": [{"name": "Carol", "email": "carol@example.com"}],
           |    "header:X-Missing": null
           |  }],
           |  "notFound": []
           |}""".stripMargin))
    }

    "only return the requested properties and bodyProperties of a full view" in {
      val properties = Properties.toProperties(Set("id", "bodyStructure", "htmlBody", "attachments", "bodyValues"))
      val bodyProperties = Properties.toProperties(Set("partId", "blobId", "name", "type", "subParts", "header:X-Author:asAddresses"))

      (serialize(fullView(properties, bodyProperties), properties, bodyProperties) \ "list").get should be(Json.parse(
        """[{
          |  "id": "1",
          |  "bodyStructure": {
          |    "partId": "1", "blobId": null, "name": null, "type": "multipart/mixed", "header:X-Author:asAddresses": null,
          |    "subParts": [
          |      {"partId": "2", "blobId": "1_2", "name": null, "type": "text/html",
          |       "header:X-Author:asAddresses": [{"name": "Dave", "email": "dave@example.com"}]},
          |      {"partId": "3", "blobId": "1_3", "name": "report.pdf", "type": "application/pdf", "header:X-Author:asAddresses": null}
          |    ]
          |  },
          |  "htmlBody": [{"partId": "2", "blobId": "1_2", "name": null, "type": "text/html",
          |    "header:X-Author:asAddresses": [{"name": "Dave", "email": "dave@example.com"}]}],
          |  "attachments": [{"partId": "3", "blobId": "1_3", "name": "report.pdf", "type": "application/pdf", "header:X-Author:asAddresses": null}],
          |  "bodyValues": {"2": {"value": "<b>Hello</b>", "isEncodingProblem": false, "isTruncated": false}}
          |}]""".stripMargin))
    }

    "keep the name of headers and addresses when the name of body parts is not requested" in {
      val properties = Properties.toProperties(Set("htmlBody"))
      val bodyProperties = Properties.toProperties(Set("headers", "header:X-Author:asAddresses"))

      (serialize(fullView(properties, bodyProperties), properties, bodyProperties) \ "list" \ 0 \ "htmlBody").get should be(Json.parse(
        """[{
          |  "headers": [
          |    {"name": "Content-Type", "value": " text/html; charset=UTF-8"},
          |    {"name": "X-Author", "value": " Dave <dave@example.com>"}
          |  ],
          |  "header:X-Author:asAddresses": [{"name": "Dave", "email": "dave@example.com"}]
          |}]""".stripMargin))
    }
  }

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
