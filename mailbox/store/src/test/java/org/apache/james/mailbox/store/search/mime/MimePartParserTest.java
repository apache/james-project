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

package org.apache.james.mailbox.store.search.mime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.apache.james.mailbox.store.extractor.DefaultTextExtractor;
import org.junit.jupiter.api.Test;

class MimePartParserTest {
    private static final int MAX_PARTS = 3;

    private static MimePart parse(String message) throws Exception {
        return parse(message, MAX_PARTS);
    }

    private static MimePart parse(String message, int maxParts) throws Exception {
        DefaultTextExtractor textExtractor = new DefaultTextExtractor();
        return new MimePartParser(textExtractor, maxParts)
            .parse(new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8)))
            .asMimePart(textExtractor)
            .block();
    }

    private static String multipart(int parts) {
        return "Subject: many\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n" +
            "--b\r\nContent-Type: text/plain\r\n\r\nx\r\n".repeat(parts) +
            "--b--\r\n";
    }

    @Test
    void parseShouldKeepThePartsUpToTheLimit() throws Exception {
        assertThat(parse(multipart(MAX_PARTS)).getAttachments()).hasSize(MAX_PARTS);
    }

    @Test
    void parseShouldIgnoreThePartsBeyondTheLimit() throws Exception {
        MimePart message = parse(multipart(MAX_PARTS + 2));

        assertThat(message.getAttachments()).hasSize(MAX_PARTS);
        assertThat(message.getHeaderCollection().getSubjectSet()).containsExactly("many");
    }

    @Test
    void parseShouldKeepTheMultipartHoldingTheLastParts() throws Exception {
        String message = "Content-Type: multipart/mixed; boundary=a\r\n\r\n--a\r\n" + multipart(MAX_PARTS + 2) + "--a--\r\n";

        assertThat(parse(message).getAttachments())
            .singleElement()
            .satisfies(nested -> assertThat(nested.getAttachments()).hasSize(MAX_PARTS));
    }

    @Test
    void parseShouldKeepTheHeadersOfAMultipartMessageWhenTheLimitIsZero() throws Exception {
        MimePart message = parse(multipart(1), 0);

        assertThat(message.getAttachments()).isEmpty();
        assertThat(message.getHeaderCollection().getSubjectSet()).containsExactly("many");
    }

    @Test
    void parseShouldKeepASinglePartMessageWhenTheLimitIsZero() throws Exception {
        MimePart message = parse("Subject: single\r\nContent-Type: text/plain\r\n\r\nbody", 0);

        assertThat(message.getHeaderCollection().getSubjectSet()).containsExactly("single");
        assertThat(message.locateFirstTextBody()).contains("body");
    }

    @Test
    void constructorShouldRejectANegativeMaximumNumberOfParts() {
        assertThatThrownBy(() -> new MimePartParser(null, -1))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
