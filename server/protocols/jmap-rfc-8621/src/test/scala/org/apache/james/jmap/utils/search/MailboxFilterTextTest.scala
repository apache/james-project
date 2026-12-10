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
 ****************************************************************/

package org.apache.james.jmap.utils.search

import org.apache.james.jmap.mail.{FilterCondition, Text}
import org.apache.james.mailbox.model.SearchQuery
import org.apache.james.mailbox.model.SearchQuery.{AddressType, Criterion}
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

import scala.jdk.CollectionConverters._

class MailboxFilterTextTest {
  private def textCondition(text: String): FilterCondition =
    FilterCondition(inMailbox = None, inMailboxOtherThan = None, before = None, after = None, hasKeyword = None,
      notKeyword = None, minSize = None, maxSize = None, hasAttachment = None, allInThreadHaveKeyword = None,
      someInThreadHaveKeyword = None, noneInThreadHaveKeyword = None, text = Some(Text(text)), from = None, to = None,
      cc = None, bcc = None, subject = None, header = None, body = None)

  private def anyField(value: String): Criterion =
    SearchQuery.or(List(SearchQuery.address(AddressType.To, value),
      SearchQuery.address(AddressType.Cc, value),
      SearchQuery.address(AddressType.Bcc, value),
      SearchQuery.address(AddressType.From, value),
      SearchQuery.subject(value),
      SearchQuery.bodyContains(value),
      SearchQuery.attachmentContains(value),
      SearchQuery.attachmentFileName(value)).asJava)

  private def criteria(text: String): java.util.List[Criterion] =
    MailboxFilter.Text.toQuery(textCondition(text)).toOption.get.asJava

  @Test
  def wordsShouldBeSplitOnWhiteSpace(): Unit =
    assertThat(MailboxFilter.Text.words("benoit release").asJava)
      .containsExactly("benoit", "release")

  @Test
  def wordsShouldIgnoreRepeatedAndSurroundingWhiteSpace(): Unit =
    assertThat(MailboxFilter.Text.words("  benoit \t\n  release ").asJava)
      .containsExactly("benoit", "release")

  @Test
  def wordsShouldNotSplitAnAddress(): Unit =
    assertThat(MailboxFilter.Text.words("ann@x.com").asJava)
      .containsExactly("ann@x.com")

  @Test
  def wordsShouldKeepAQuotedPhraseAsOneValue(): Unit =
    assertThat(MailboxFilter.Text.words("benoit \"release notes\" ann@x.com").asJava)
      .containsExactly("benoit", "release notes", "ann@x.com")

  @Test
  def wordsShouldTrimAPhraseAndJoinItsWordsWithOneSpace(): Unit =
    assertThat(MailboxFilter.Text.words("\" release \t notes \"").asJava)
      .containsExactly("release notes")

  @Test
  def wordsShouldStartAPhraseInsideAWord(): Unit =
    assertThat(MailboxFilter.Text.words("benoit\"release notes\"").asJava)
      .containsExactly("benoit", "release notes")

  @Test
  def wordsShouldKeepAnAddressInsideAQuotedPhrase(): Unit =
    assertThat(MailboxFilter.Text.words("\"ann@x.com wrote\"").asJava)
      .containsExactly("ann@x.com wrote")

  @Test
  def wordsShouldIgnoreAnUnmatchedQuote(): Unit =
    assertThat(MailboxFilter.Text.words("\"benoit\" release \"notes now").asJava)
      .containsExactly("benoit", "release", "notes", "now")

  @Test
  def wordsShouldDropAnEmptyPhrase(): Unit =
    assertThat(MailboxFilter.Text.words("\"\" benoit \" \"").asJava)
      .containsExactly("benoit")

  @Test
  def wordsShouldBeEmptyForBlankText(): Unit = {
    assertThat(MailboxFilter.Text.words("").asJava).isEmpty()
    assertThat(MailboxFilter.Text.words(" \t ").asJava).isEmpty()
  }

  @Test
  def wordsShouldBeSplitOnUnicodeWhiteSpace(): Unit =
    assertThat(MailboxFilter.Text.words("benoit\u2003release").asJava)
      .containsExactly("benoit", "release")

  @Test
  def oneWordWithSurroundingWhiteSpaceShouldBeSearchedAsBefore(): Unit =
    assertThat(criteria(" release "))
      .containsExactly(anyField(" release "))

  @Test
  def aQuotedPhraseAloneShouldBeSearchedWithoutItsQuotes(): Unit =
    assertThat(criteria("\"release notes\""))
      .containsExactly(anyField("release notes"))

  @Test
  def oneWordShouldSearchItInAnyField(): Unit =
    assertThat(criteria("release"))
      .containsExactly(anyField("release"))

  @Test
  def anAddressShouldBeSearchedAsOneValue(): Unit =
    assertThat(criteria("ann@x.com"))
      .containsExactly(anyField("ann@x.com"))

  @Test
  def eachWordShouldBeSearchedInAnyField(): Unit =
    assertThat(criteria("benoit release"))
      .containsExactly(anyField("benoit"), anyField("release"))

  @Test
  def aQuotedPhraseShouldBeSearchedAsOneValue(): Unit =
    assertThat(criteria("\"release notes\" benoit"))
      .containsExactly(anyField("release notes"), anyField("benoit"))

  @Test
  def textWithAPipeShouldBeSearchedAsOneValue(): Unit =
    assertThat(criteria("foo | bar"))
      .containsExactly(anyField("foo | bar"))

  @Test
  def textWithAWordStartingWithAMinusShouldBeSearchedAsOneValue(): Unit =
    assertThat(criteria("foo -bar"))
      .containsExactly(anyField("foo -bar"))

  @Test
  def aWordWithoutLetterOrDigitShouldNotBeSearched(): Unit = {
    assertThat(criteria("release - notes"))
      .containsExactly(anyField("release"), anyField("notes"))
    assertThat(criteria("sales & marketing"))
      .containsExactly(anyField("sales"), anyField("marketing"))
  }

  @Test
  def oneWordBesideAWordWithoutLetterOrDigitShouldBeSearchedAlone(): Unit =
    assertThat(criteria("release -"))
      .containsExactly(anyField("release"))

  @Test
  def textWithoutLetterOrDigitShouldBeSearchedAsBefore(): Unit =
    assertThat(criteria("- &"))
      .containsExactly(anyField("- &"))

  @Test
  def blankTextShouldBeSearchedAsBefore(): Unit = {
    assertThat(criteria("")).containsExactly(anyField(""))
    assertThat(criteria("  ")).containsExactly(anyField("  "))
  }

  @Test
  def wordsUpToTheLimitShouldEachBeSearchedInAnyField(): Unit = {
    val words = (1 to MailboxFilter.Text.MaxWordsSearchedSeparately).map(i => s"word$i").toList

    assertThat(criteria(words.mkString(" ")))
      .containsExactlyElementsOf(words.map(anyField).asJava)
  }

  @Test
  def textAboveTheWordLimitShouldBeSearchedAsOneValue(): Unit = {
    val text = (0 to MailboxFilter.Text.MaxWordsSearchedSeparately).map(i => s"word$i").mkString(" ")

    assertThat(criteria(text))
      .containsExactly(anyField(text))
  }
}
