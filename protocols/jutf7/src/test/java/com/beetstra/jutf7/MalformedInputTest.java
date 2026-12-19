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
package com.beetstra.jutf7;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class MalformedInputTest {
    private static final String UTF_7 = "UTF-7";
    private static final String MODIFIED_UTF_7 = "X-MODIFIED-UTF-7";

    @ParameterizedTest
    @ValueSource(strings = {"UTF-7", "unicode-1-1-utf-7", "X-UTF-7-OPTIONAL", "X-MODIFIED-UTF-7", "x-imap4-modified-utf7"})
    void charsetsShouldBeRegistered(String name) {
        assertThat(Charset.isSupported(name)).isTrue();
    }

    @ParameterizedTest
    @CsvSource(ignoreLeadingAndTrailingWhitespace = false, value = {
        "UTF-7,café,caf�",
        "UTF-7,+é,�",
        "UTF-7,+éAOk- ok,�é ok",
        "UTF-7,+A,�",
        "UTF-7,ok +AOkA,ok é�",
        "UTF-7,+A ok, �ok",
        "X-MODIFIED-UTF-7,café,caf�",
        "X-MODIFIED-UTF-7,&éAOk-,�é",
        "X-MODIFIED-UTF-7,&,�",
        "X-MODIFIED-UTF-7,&AOk,é�"})
    void malformedInputShouldBeReplaced(String charset, String input, String expected) {
        assertThat(new String(bytes(input), Charset.forName(charset))).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({
        "UTF-7,café", "UTF-7,+é", "UTF-7,+A", "UTF-7,+AOkA",
        "X-MODIFIED-UTF-7,café", "X-MODIFIED-UTF-7,&é", "X-MODIFIED-UTF-7,&", "X-MODIFIED-UTF-7,&AOk"})
    void malformedInputShouldBeReportedWhenAsked(String charset, String input) {
        assertThatThrownBy(() -> Charset.forName(charset).newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes(input))))
            .isInstanceOf(MalformedInputException.class);
    }

    @Test
    void malformedInputShouldBeIgnoredWhenAsked() throws Exception {
        assertThat(Charset.forName(UTF_7).newDecoder()
                .onMalformedInput(CodingErrorAction.IGNORE)
                .decode(ByteBuffer.wrap(bytes("café +A")))
                .toString())
            .isEqualTo("caf ");
    }

    @Test
    void readerShouldReplaceMalformedInput() throws Exception {
        assertThat(new BufferedReader(new InputStreamReader(new ByteArrayInputStream(bytes("word +é word +AOk- +A")), UTF_7)).readLine())
            .startsWith("word � word é ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"café +é +A, ok +AOkA- x+AOkA4Q-+AOkA", "+A", "+-+AOk-+", "+/ z+A"})
    void smallBuffersShouldNotChangeTheDecodedText(String input) {
        String expected = new String(bytes(input), Charset.forName(UTF_7));

        for (int inSize = 1; inSize < 5; inSize++) {
            for (int outSize = 2; outSize < 5; outSize++) {
                assertThat(decodeWithBuffers(Charset.forName(UTF_7).newDecoder(), bytes(input), inSize, outSize))
                    .isEqualTo(expected);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {UTF_7, MODIFIED_UTF_7})
    void resetShouldForgetAnUnfinishedSequence(String charset) {
        CharsetDecoder decoder = Charset.forName(charset).newDecoder();
        decoder.decode(ByteBuffer.wrap(bytes(charset.equals(UTF_7) ? "+AO" : "&AO")), CharBuffer.allocate(8), false);
        decoder.reset();

        assertThat(decodeWithBuffers(decoder, bytes("AOk"), 8, 8)).isEqualTo("AOk");
    }

    @ParameterizedTest
    @ValueSource(strings = {"+", "+A", "+é", "é", "+AOk-", "+A-"})
    void decodingTimeShouldBeLinear(String pattern) {
        byte[] input = bytes(pattern.repeat(4 * 1024 * 1024 / pattern.length()));

        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(10), () -> new String(input, Charset.forName(UTF_7)));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String decodeWithBuffers(CharsetDecoder decoder, byte[] input, int inSize, int outSize) {
        decoder.onMalformedInput(CodingErrorAction.REPLACE);
        ByteBuffer in = ByteBuffer.allocate(inSize);
        CharBuffer out = CharBuffer.allocate(outSize);
        StringBuilder result = new StringBuilder();
        int position = 0;
        CoderResult coderResult;
        do {
            while (in.hasRemaining() && position < input.length) {
                in.put(input[position++]);
            }
            in.flip();
            coderResult = decoder.decode(in, out, position == input.length);
            in.compact();
            drain(out, result);
        } while (coderResult.isOverflow() || position < input.length);
        do {
            coderResult = decoder.flush(out);
            drain(out, result);
        } while (coderResult.isOverflow());
        return result.toString();
    }

    private static void drain(CharBuffer out, StringBuilder result) {
        out.flip();
        result.append(out);
        out.clear();
    }
}
