/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 * http://www.apache.org/licenses/LICENSE-2.0                   *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 * ***************************************************************/

package org.apache.james.jmap.mail

import java.nio.charset.StandardCharsets
import java.time.ZoneId

import org.apache.james.mime4j.dom.Message
import org.apache.james.mime4j.message.{BodyPartBuilder, MultipartBuilder}
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

import scala.jdk.CollectionConverters._

class EmailBodyPartDepthTest {
  private val BLOB_ID: BlobId = BlobId.of("1").get

  private def nested(depth: Int): Message = {
    var part = BodyPartBuilder.create().setBody("content", StandardCharsets.UTF_8)
    (0 until depth).foreach(_ => part = BodyPartBuilder.create()
      .setBody(MultipartBuilder.create("mixed").addBodyPart(part).build()))
    Message.Builder.of()
      .setBody(MultipartBuilder.create("mixed").addBodyPart(part).build())
      .build()
  }

  // A chain of multiparts nested `depth` levels, holding two parts at its bottom, followed by an attachment
  private def nestedThenAttachment(depth: Int): Message = {
    var part = BodyPartBuilder.create()
      .setBody(MultipartBuilder.create("mixed")
        .addBodyPart(BodyPartBuilder.create().setBody("first", StandardCharsets.UTF_8))
        .addBodyPart(BodyPartBuilder.create().setBody("second", StandardCharsets.UTF_8))
        .build())
    (1 until depth).foreach(_ => part = BodyPartBuilder.create()
      .setBody(MultipartBuilder.create("mixed").addBodyPart(part).build()))
    Message.Builder.of()
      .setBody(MultipartBuilder.create("mixed")
        .addBodyPart(part)
        .addBodyPart(BodyPartBuilder.create()
          .setBody("attachment", StandardCharsets.UTF_8)
          .setContentDisposition("attachment", "file.txt"))
        .build())
      .build()
  }

  private def depth(part: EmailBodyPart): Int = 1 + part.subParts.getOrElse(List()).map(depth).maxOption.getOrElse(0)

  private def deepest(part: EmailBodyPart): EmailBodyPart = part.subParts.flatMap(_.headOption).map(deepest).getOrElse(part)

  private def partIds(part: EmailBodyPart): List[String] = part.partId.serialize :: part.subParts.getOrElse(List()).flatMap(partIds)

  private def partIds(part: MinimalEmailBodyPart): List[String] = part.partId.serialize :: part.subParts.getOrElse(List()).flatMap(partIds)

  @Test
  def shouldKeepTheStructureOfMessagesNestedWithinTheBound(): Unit = {
    val part = EmailBodyPart.of(None, ZoneId.of("UTC"), BLOB_ID, nested(10)).get

    assertThat(depth(part)).isEqualTo(12)
  }

  @Test
  def shouldPresentThePartsNestedPastTheBoundAsASinglePart(): Unit = {
    val message = nested(5_000)

    val part = EmailBodyPart.of(None, ZoneId.of("UTC"), BLOB_ID, message).get

    assertThat(depth(part)).isEqualTo(EmailBodyPart.MAX_MIME_DEPTH + 1)
    assertThat(deepest(part).subParts.contains(Nil)).isTrue
    assertThat(deepest(part).blobId.isEmpty).isTrue
    assertThat(part.attachments.isEmpty).isTrue
    assertThat(partIds(part).asJava)
      .isEqualTo(partIds(MinimalEmailBodyPart.of(None, ZoneId.of("UTC"), BLOB_ID, message).get).asJava)
  }

  @Test
  def thePartsFollowingPartsNestedPastTheBoundShouldKeepTheirPartIds(): Unit = {
    val levels = EmailBodyPart.MAX_MIME_DEPTH + 8
    val message = nestedThenAttachment(levels)
    // The root, the nested multiparts and the two parts at their bottom come before the attachment
    val attachmentPartId = 1 + levels + 2 + 1

    val part = EmailBodyPart.of(None, ZoneId.of("UTC"), BLOB_ID, message).get
    val minimalPart = MinimalEmailBodyPart.of(None, ZoneId.of("UTC"), BLOB_ID, message).get

    assertThat(part.subParts.get.last.partId.serialize).isEqualTo(attachmentPartId.toString)
    assertThat(part.attachments.map(_.blobId.get.value.value).asJava).containsExactly(s"1_$attachmentPartId")
    assertThat(minimalPart.subParts.get.last.partId.serialize).isEqualTo(attachmentPartId.toString)
    assertThat(minimalPart.subParts.get.last.blobId.get.value.value).isEqualTo(s"1_$attachmentPartId")
  }

  @Test
  def thePartsFollowingPartsNestedWithinTheBoundShouldKeepTheirPartIds(): Unit = {
    val levels = 10
    val message = nestedThenAttachment(levels)
    val attachmentPartId = 1 + levels + 2 + 1

    val part = EmailBodyPart.of(None, ZoneId.of("UTC"), BLOB_ID, message).get

    assertThat(part.subParts.get.last.partId.serialize).isEqualTo(attachmentPartId.toString)
  }
}
