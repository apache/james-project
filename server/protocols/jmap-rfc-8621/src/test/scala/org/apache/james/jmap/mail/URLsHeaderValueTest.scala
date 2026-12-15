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

package org.apache.james.jmap.mail

import java.util.stream.Stream

import org.apache.james.mime4j.codec.DecodeMonitor
import org.apache.james.mime4j.field.ContentLocationFieldImpl
import org.apache.james.mime4j.stream.RawField
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

object URLsHeaderValueTest {
  def values(): Stream[String] = Stream.of(
    "<mailto:unsubscribe@list.example.com?subject=unsubscribe>, <https://list.example.com/unsubscribe?id=1&t=2>",
    "<https://list.example.com/u/abc>",
    "<mailto:list@example.com>",
    "<https://lists.example.org/archives/list/>",
    "<mailto:a@b>,\r\n <https://c/d>",
    "<mailto:a@b>,\r\n\t<https://c/d>",
    "<https://a> (a comment (nested)), <mailto:b>",
    "<https://a> (a comment with a \\) quoted pair), <mailto:b>",
    "\"<https://quoted>\", <mailto:c>",
    "\"<https://quo\\\"ted>\"",
    "<https://a\\b>",
    "<https://a>, \"unterminated",
    "<https://a>, (unterminated",
    "<https://exa mple.com/with space>",
    "<https://é.fr/ü>",
    "",
    "   ",
    "<a> <b>",
    "List: <https://x>",
    "NO",
    "<>, <https://x>",
    ",,<https://x>,,")
}

class URLsHeaderValueTest {
  // The strict parser used before: its JavaCC parser allocates about 40 KB per call
  private def fromStrictParser(field: RawField): URLsHeaderValue = {
    val url: Option[List[HeaderURL]] = Option(ContentLocationFieldImpl.PARSER.parse(field, DecodeMonitor.SILENT).getLocation)
      .map(urls => urls.split(',')
        .toList
        .filter(url => url.startsWith("<") && url.endsWith(">"))
        .map(HeaderURL.from))
    URLsHeaderValue(url.filter(_.nonEmpty))
  }

  @ParameterizedTest
  @MethodSource(Array("values"))
  def fromShouldMatchTheStrictParser(value: String): Unit = {
    val field = new RawField("List-Unsubscribe", value)

    assertThat(URLsHeaderValue.from(field)).isEqualTo(fromStrictParser(field))
  }

  @Test
  def fromShouldDropCommentsAndFolding(): Unit = {
    val field = new RawField("List-Unsubscribe", "<mailto:a@b> (comment),\r\n <https://c/d>")

    assertThat(URLsHeaderValue.from(field))
      .isEqualTo(URLsHeaderValue(Some(List(HeaderURL.from("<mailto:a@b>"), HeaderURL.from("<https://c/d>")))))
  }
}
