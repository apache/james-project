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

package org.apache.james.mailbox.store.extractor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.apache.james.mailbox.extractor.ParsedContent;
import org.apache.james.mailbox.extractor.TextExtractor;
import org.apache.james.mailbox.model.ContentType;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JsoupTextExtractorTest {

    private static final ContentType TEXT_HTML_CONTENT_TYPE = ContentType.of("text/html");
    private static final String HTML_TEXT_CONTENT = "HTML pages can include a lot of null '\0' character. But still expecting the content can be parsed." +
        "Jsoup 1.12.1 thinks a file containing more than 10 null characters can be a binary file";
    private static final String NULL_CHARACTERS = "\0\0\0\0\0\0\0\0\0\0";
    private static final String FULL_CONTENT = HTML_TEXT_CONTENT + NULL_CHARACTERS;

    TextExtractor textExtractor;

    @BeforeEach
    void setUp() {
        textExtractor = new JsoupTextExtractor();
    }

    @Test
    void extractedTextFromHtmlShouldNotContainTheContentOfTitleTag() throws Exception {
        InputStream inputStream = ClassLoader.getSystemResourceAsStream("documents/html.txt");

        assertThat(textExtractor.extractContent(inputStream, TEXT_HTML_CONTENT_TYPE).getTextualContent().get())
                .doesNotContain("*|MC:SUBJECT|*");
    }

    @Test
    void extractContentShouldHandlePlainText() throws Exception {
        InputStream inputStream = new ByteArrayInputStream("myText".getBytes(StandardCharsets.UTF_8));

        assertThat(textExtractor.extractContent(inputStream, ContentType.of("text/plain")).getTextualContent())
                .contains("myText");
    }

    @Test
    void extractContentShouldHandlePlainTextWithCharset() throws Exception {
        InputStream inputStream = new ByteArrayInputStream("myText".getBytes(StandardCharsets.UTF_8));

        assertThat(textExtractor.extractContent(inputStream, ContentType.of("text/plain; charset=utf-8")).getTextualContent())
                .contains("myText");
    }

    @Test
    void extractContentShouldHandleArbitraryTextMediaType() throws Exception {
        InputStream inputStream = new ByteArrayInputStream("myText".getBytes(StandardCharsets.UTF_8));

        assertThat(textExtractor.extractContent(inputStream, ContentType.of("text/arbitrary")).getTextualContent())
                .isEmpty();
    }

    @Test
    void extractContentShouldReturnEmptyWhenNullData() throws Exception {
        assertThat(textExtractor.extractContent(null, TEXT_HTML_CONTENT_TYPE))
            .isEqualTo(ParsedContent.empty());
    }

    @Test
    void extractContentShouldReturnEmptyWhenNullContentType() throws Exception {
        InputStream inputStream = ClassLoader.getSystemResourceAsStream("documents/html.txt");

        assertThat(textExtractor.extractContent(inputStream, null))
            .isEqualTo(ParsedContent.empty());
    }

    @Test
    void extractContentShouldNotThrowWhenContainingNullCharacters() throws Exception {
        InputStream inputStream = textContentWithManyNullCharacters();

        assertThat(textExtractor.extractContent(inputStream, TEXT_HTML_CONTENT_TYPE)
                .getTextualContent())
            .hasValueSatisfying(text -> assertThat(text)
                .contains(HTML_TEXT_CONTENT.replace("\0", "")));
    }

    @Test
    void extractContentShouldTakeIntoAccountCharsetWhenPlainText() throws Exception {
        InputStream inputStream = ClassLoader.getSystemResourceAsStream("documents/simple-text-iso-8859-1.txt");
        assertThat(inputStream).isNotNull();
        assertThat(textExtractor.extractContent(inputStream, ContentType.of("text/plain; charset=ISO-8859-1"))
            .getTextualContent())
            .contains("\"é\" This text is not UTF-8 \"à\"");
    }

    @Test
    void extractContentTakeIntoAccountCharsetWhenHTML() throws Exception {
        InputStream inputStream = ClassLoader.getSystemResourceAsStream("documents/html-iso-8859-1.html");
        assertThat(inputStream).isNotNull();
        assertThat(textExtractor.extractContent(inputStream, ContentType.of("text/html; charset=ISO-8859-1"))
            .getTextualContent())
            .contains("\"é\" this is a simple HTML text \"à\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<p>a</p>b<div>c<br>d</div>",
        "x<object>y</object>z",
        "x<object><span></span></object>z",
        "x<object><object><b>y</b></object></object><button>z</button>t",
        "x<object> <span> </span></object>y",
        "a<pre>  b\n  c </pre>d",
        "<ul><li>a</li><li>b</li></ul><select><option>c</option><option>d</option></select>e",
        "<span>a<div>b</div>c</span>d",
    })
    void textShouldMatchJsoupText(String html) {
        Document document = Jsoup.parse(html);

        assertThat(JsoupTextExtractor.text(document)).isEqualTo(document.text());
    }

    @Test
    void textShouldBeLinearWithNestedTextBoundaryElements() {
        Document document = Jsoup.parse("x" + "<object>".repeat(500) + "<br>".repeat(500_000));

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> JsoupTextExtractor.text(document));
    }

    private InputStream textContentWithManyNullCharacters() {
        return new ByteArrayInputStream(FULL_CONTENT.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void parseHtmlShouldNotAmplifyFormattingElementReconstruction() {
        int repetitions = 10_000;

        // Without unwrapping, every repetition recreates the 12 formatting elements: 120,000+ elements
        assertThat(JsoupTextExtractor.parseHtml(new StringReader(formattingReconstructionHtml(repetitions))).getAllElements())
            .hasSizeLessThan(repetitions + 10);
    }

    @Test
    void extractContentShouldKeepTheTextOfFormattingElements() throws Exception {
        InputStream inputStream = new ByteArrayInputStream("<p>a <b>bold</b><i>italic</i> <a href=\"x\">link</a></p><p>next</p>".getBytes(StandardCharsets.UTF_8));

        assertThat(textExtractor.extractContent(inputStream, TEXT_HTML_CONTENT_TYPE).getTextualContent())
            .contains("a bolditalic link next");
    }

    private static String formattingReconstructionHtml(int repetitions) {
        StringBuilder html = new StringBuilder("<p>");
        for (String tag : new String[]{"b", "big", "code", "em", "font", "i", "s", "small", "strike", "strong", "tt", "u"}) {
            html.append('<').append(tag);
            for (int i = 0; i < 512; i++) {
                html.append(" a").append(tag).append('_').append(i).append("=1");
            }
            html.append('>');
        }
        for (int i = 0; i < repetitions; i++) {
            html.append("<p>x");
        }
        return html.toString();
    }
}