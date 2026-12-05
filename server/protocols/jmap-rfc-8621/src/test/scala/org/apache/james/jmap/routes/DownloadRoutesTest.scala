/***************************************************************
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

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class DownloadRoutesTest {
  @Test
  def isActiveContentShouldNotFailOnSemicolonsOnly(): Unit = {
    assertThat(DownloadRoutes.isActiveContent(";")).isTrue
    assertThat(DownloadRoutes.isActiveContent(";;;")).isTrue
  }

  @ParameterizedTest
  @ValueSource(strings = Array("text/html", "TEXT/HTML; charset=utf-8", ",text/html", "text/plain,text/html", "text/plain, text/html;charset=utf-8",
    "text/plain;a=b,text/html", "image/svg+xml", "application/rss+xml", "video/x+xml", "multipart/x-mixed-replace", "text/plain/html",
    "text /plain", "text", "", "application/javascript", "application/pdf; name=\"a,b.pdf\",text/html", "application/pdf; name=a,text/html"))
  def isActiveContentShouldBeTrueForTypesNotKnownToBePassive(contentType: String): Unit =
    assertThat(DownloadRoutes.isActiveContent(contentType)).isTrue

  @ParameterizedTest
  @ValueSource(strings = Array("text/plain", " Text/Plain ; charset=utf-8", "image/png", "application/pdf", "message/rfc822", "video/mp4", "audio/ogg",
    "application/pdf; name=\"Scan 1,2.pdf\"", "image/jpeg; name=\"a\\\"b,c.jpg\"", "image/jpg", "image/pjpeg", "image/tiff", "image/heic", "image/heif",
    "text/csv", "text/calendar; method=REQUEST", "text/vcard", "text/markdown", "application/json"))
  def isActiveContentShouldBeFalseForPassiveTypes(contentType: String): Unit =
    assertThat(DownloadRoutes.isActiveContent(contentType)).isFalse

  @Test
  def attachmentContentDispositionShouldEscapeQuotesAndBackslashes(): Unit = {
    assertThat(DownloadRoutes.attachmentContentDisposition("x\"; filename*=UTF-8''evil.html"))
      .isEqualTo("attachment; filename=\"x\\\"; filename*=UTF-8''evil.html\"")
    assertThat(DownloadRoutes.attachmentContentDisposition("a\\b.txt"))
      .isEqualTo("attachment; filename=\"a\\\\b.txt\"")
  }

  @Test
  def attachmentContentDispositionShouldStripControlCharacters(): Unit = {
    assertThat(DownloadRoutes.attachmentContentDisposition("a\r\nb\u0000.txt"))
      .isEqualTo("attachment; filename=\"ab.txt\"")
    assertThat(DownloadRoutes.attachmentContentDisposition("\r\n"))
      .isEqualTo("attachment")
  }

  @Test
  def attachmentContentDispositionShouldPercentEncodeNonAsciiNames(): Unit =
    assertThat(DownloadRoutes.attachmentContentDisposition("été \"x\".txt"))
      .isEqualTo("attachment; filename=\"ete \\\"x\\\".txt\"; filename*=UTF-8''%C3%A9t%C3%A9%20%22x%22.txt")

  @Test
  def attachmentContentDispositionShouldReplaceOtherNonAsciiCharactersInTheAsciiFallback(): Unit =
    assertThat(DownloadRoutes.attachmentContentDisposition("日本.txt"))
      .isEqualTo("attachment; filename=\"__.txt\"; filename*=UTF-8''%E6%97%A5%E6%9C%AC.txt")
}
