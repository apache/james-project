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
package org.apache.james.transport.mailets.jsieve;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;

class BodyMatcherTest {
    private static final List<String> TEXT_PLAIN = ImmutableList.of("text/plain");
    private static final String MULTIPART = "Content-Type: multipart/mixed; boundary=b\r\n\r\n" +
        "--b\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: base64\r\n\r\nw6l0w6kgdG8gbWF0Y2g=\r\n" +
        "--b\r\nContent-Type: text/html\r\n\r\n<p>markup</p>\r\n" +
        "--b--\r\n";

    @ParameterizedTest
    @ValueSource(ints = {8180, 8185, 8191, 8192, 8193, 16380, 16384, 16390, 100_000})
    void shouldFindAPhraseWhateverItsPosition(int position) throws Exception {
        InputStream content = stream(Strings.repeat("a", position) + "To Match" + Strings.repeat("b", 50));

        assertThat(new BodyMatcher(ImmutableList.of("absent", "tO mATCH")).matchesRaw(content)).isTrue();
    }

    @Test
    void shouldFindAPhraseLongerThanAChunk() throws Exception {
        String phrase = Strings.repeat("abc", 10_000);

        assertThat(new BodyMatcher(ImmutableList.of("absent", phrase)).matchesRaw(stream(Strings.repeat("x", 9_000) + phrase))).isTrue();
        assertThat(new BodyMatcher(ImmutableList.of(phrase + "d")).matchesRaw(stream(Strings.repeat("x", 9_000) + phrase))).isFalse();
    }

    @Test
    void shouldReadTheContentOnceWhateverTheNumberOfPhrases() throws Exception {
        List<String> phrases = IntStream.range(0, 100).mapToObj(i -> "absent" + i).collect(ImmutableList.toImmutableList());

        // a stream that was read can not be read again
        assertThat(new BodyMatcher(ImmutableList.<String>builder().addAll(phrases).add("to match").build())
            .matchesParts(stream(MULTIPART), TEXT_PLAIN)).isTrue();
        assertThat(new BodyMatcher(phrases).matchesParts(stream(MULTIPART), TEXT_PLAIN)).isFalse();
    }

    @Test
    void shouldFoldTheCaseOfAsciiLettersOnly() throws Exception {
        assertThat(new BodyMatcher(ImmutableList.of("éTé")).matchesParts(stream(MULTIPART), TEXT_PLAIN)).isTrue();
        assertThat(new BodyMatcher(ImmutableList.of("ÉtÉ")).matchesParts(stream(MULTIPART), TEXT_PLAIN)).isFalse();
    }

    @Test
    void rawSearchShouldReadTheContentAsUtf8() throws Exception {
        assertThat(new BodyMatcher(ImmutableList.of("éTé")).matchesRaw(stream("un été à la mer"))).isTrue();
    }

    @Test
    void shouldOnlySearchThePartsOfTheContentTypes() throws Exception {
        assertThat(new BodyMatcher(ImmutableList.of("markup")).matchesParts(stream(MULTIPART), TEXT_PLAIN)).isFalse();
        assertThat(new BodyMatcher(ImmutableList.of("markup")).matchesParts(stream(MULTIPART), ImmutableList.of("text/html"))).isTrue();
    }

    @Test
    void shouldSearchAPartOfUnknownCharset() throws Exception {
        String message = "Content-Type: text/plain; charset=unknown-one\r\n\r\nSome text to match\r\n";

        assertThat(new BodyMatcher(ImmutableList.of("to match")).matchesParts(stream(message), TEXT_PLAIN)).isTrue();
    }

    @Test
    void shouldFindAPhraseOverlappingItself() throws Exception {
        assertThat(new BodyMatcher(ImmutableList.of("aabaaa")).matchesRaw(stream("aabaabaaab"))).isTrue();
        assertThat(new BodyMatcher(ImmutableList.of("aabaaa")).matchesRaw(stream("aabaabaabaab"))).isFalse();
    }

    @Test
    void aMatchShouldNotSpanTwoParts() throws Exception {
        String message = "Content-Type: multipart/mixed; boundary=b\r\n\r\n" +
            "--b\r\nContent-Type: text/plain\r\n\r\nsome te\r\n" +
            "--b\r\nContent-Type: text/plain\r\n\r\nxt to match\r\n" +
            "--b--\r\n";

        assertThat(new BodyMatcher(ImmutableList.of("some text")).matchesParts(stream(message), TEXT_PLAIN)).isFalse();
        assertThat(new BodyMatcher(ImmutableList.of("some text", "TO match")).matchesParts(stream(message), TEXT_PLAIN)).isTrue();
    }

    @Test
    void emptyPhraseShouldMatch() throws Exception {
        assertThat(new BodyMatcher(ImmutableList.of("")).matchesRaw(stream(""))).isTrue();
        assertThat(new BodyMatcher(ImmutableList.of("absent", "")).matchesParts(stream(MULTIPART), TEXT_PLAIN)).isTrue();
    }

    @Test
    void emptyPhraseShouldNotMatchWhenNoPartOfTheContentTypes() throws Exception {
        assertThat(new BodyMatcher(ImmutableList.of("")).matchesParts(stream(MULTIPART), ImmutableList.of("text/calendar"))).isFalse();
    }

    private InputStream stream(String content) {
        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }
}
