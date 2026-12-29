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

package org.apache.james.spamassassin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PartTruncatingOutputStreamTest {
    private static final String LARGE = "QUJD".repeat(10) + "\r\n" + "REVG".repeat(10) + "\r\n";

    @ParameterizedTest
    @ValueSource(strings = {"", "-", "--", "\r\n", "a", "a\r\n-\r\n--\r\n\r\n\r\nb", "a\n\nb\n--c", "a\r\rb"})
    void shouldNotAlterPartsWithinTheLimit(String message) throws Exception {
        assertThat(truncate(message, 10)).isEqualTo(message);
    }

    @Test
    void shouldTruncateALargePart() throws Exception {
        assertThat(truncate(LARGE, 4)).isEqualTo("QUJD");
    }

    @Test
    void shouldKeepTheHeadersAndPartsFollowingALargePart() throws Exception {
        assertThat(truncate("Subject: a\r\n\r\n--b\r\nX: 1\r\n\r\n" + LARGE + "--b\r\nX: 2\r\n\r\nharmful\r\n--b--\r\n", 12))
            .isEqualTo("Subject: a\r\n\r\n--b\r\nX: 1\r\n\r\nQUJDQUJDQUJ\r\n--b\r\nX: 2\r\n\r\nharmful\r\n--b--\r\n");
    }

    @Test
    void largeHeadersShouldNotHideTheBody() throws Exception {
        assertThat(truncate("X: " + "a".repeat(50) + "\r\n\r\nharmful", 8)).isEqualTo("X: aaaaa\r\n\r\nharmful");
    }

    @Test
    void shouldSupportLineFeedOnly() throws Exception {
        assertThat(truncate("a".repeat(50) + "\n--b\nc", 8)).isEqualTo("aaaaaaaa\r\n--b\nc");
    }

    @Test
    void shouldKeepTheDelimiterWhateverTheLimit() throws Exception {
        for (int limit = 5; limit < 60; limit++) {
            assertThat(truncate("a".repeat(30) + "\r\n--b\r\n", limit))
                .as("limit " + limit)
                .endsWith("\n--b\r\n");
        }
    }

    private static String truncate(String message, int limit) throws Exception {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        new PartTruncatingOutputStream(result, limit).write(message.getBytes(StandardCharsets.US_ASCII));
        return result.toString(StandardCharsets.US_ASCII);
    }
}
