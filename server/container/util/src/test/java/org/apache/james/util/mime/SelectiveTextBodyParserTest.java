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

package org.apache.james.util.mime;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.apache.james.mime4j.codec.DecodeMonitor;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.dom.Multipart;
import org.apache.james.mime4j.dom.TextBody;
import org.apache.james.mime4j.message.BasicBodyFactory;
import org.apache.james.mime4j.message.DefaultMessageBuilder;
import org.apache.james.mime4j.stream.MimeConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class SelectiveTextBodyParserTest {
    private static final String CSV = "Content-Type: text/csv\r\n" +
        "Content-Disposition: attachment; filename=\"data.csv\"\r\n" +
        "Content-Transfer-Encoding: base64\r\n" +
        "\r\n" +
        Base64.getMimeEncoder().encodeToString("a,b\r\n1,2\r\n".getBytes(StandardCharsets.UTF_8)) + "\r\n";
    private static final String TEXT = "Content-Type: text/plain; charset=UTF-8\r\n" +
        "Content-Transfer-Encoding: quoted-printable\r\n" +
        "\r\n" +
        "the text body=3D\r\n";
    private static final String HTML = "Content-Type: text/html; charset=UTF-8\r\n" +
        "\r\n" +
        "<p>the html body</p>\r\n";

    private static String multipart(String subType, String boundary, String... parts) {
        StringBuilder builder = new StringBuilder("Content-Type: multipart/" + subType + "; boundary=\"" + boundary + "\"\r\n\r\n");
        for (String part : parts) {
            builder.append("--").append(boundary).append("\r\n").append(part);
        }
        return builder.append("--").append(boundary).append("--\r\n").toString();
    }

    static Stream<String> messages() {
        return Stream.of(
            // A single part message is read whatever its subtype
            CSV,
            TEXT,
            "Content-Type: text/x-vcard\r\n\r\nBEGIN:VCARD\r\n",
            // A text attachment before the body
            multipart("mixed", "b", CSV, TEXT),
            multipart("mixed", "b", CSV, HTML),
            // A text/plain attachment
            multipart("mixed", "b", "Content-Type: text/plain\r\nContent-Disposition: attachment\r\n\r\nattached\r\n", HTML),
            multipart("mixed", "b", "Content-Type: TEXT/PLAIN\r\nContent-Disposition: ATTACHMENT\r\n\r\nattached\r\n", TEXT),
            // Only attachments: nothing is extracted
            multipart("mixed", "b", "Content-Type: text/plain\r\nContent-Disposition: attachment\r\n\r\nattached\r\n", CSV),
            // Inline parts, with and without Content-ID
            multipart("mixed", "b", "Content-Type: text/plain\r\nContent-Disposition: inline\r\n\r\ninlined\r\n", CSV),
            multipart("mixed", "b", "Content-Type: text/html\r\nContent-Disposition: inline\r\nContent-ID: <a@b>\r\n\r\n<p>cid</p>\r\n", TEXT),
            multipart("related", "b", "Content-Type: text/html\r\nContent-Disposition: inline\r\nContent-ID: <a@b>\r\n\r\n<p>cid</p>\r\n"),
            // Alternatives, nested
            multipart("alternative", "b", TEXT, HTML),
            multipart("mixed", "a", CSV, multipart("alternative", "b", TEXT, multipart("related", "c", HTML, CSV)), CSV),
            multipart("mixed", "a", multipart("mixed", "b", CSV), TEXT),
            // Embedded messages are not descended into
            multipart("mixed", "b", "Content-Type: message/rfc822\r\n\r\nSubject: embedded\r\n" + TEXT, HTML),
            multipart("mixed", "b", "Content-Type: message/rfc822\r\n\r\nSubject: embedded\r\n" + TEXT),
            "Content-Type: message/rfc822\r\n\r\nSubject: embedded\r\n" + TEXT);
    }

    @ParameterizedTest
    @MethodSource("messages")
    void extractShouldNotChangeWhenSkippingTheTextPartsItDoesNotRead(String message) throws Exception {
        DefaultMessageBuilder builder = new DefaultMessageBuilder();
        builder.setMimeEntityConfig(MimeConfig.PERMISSIVE);
        Message fullyDecoded = builder.parseMessage(asStream(message));

        Message selectivelyDecoded = new SelectiveTextBodyParser(MimeConfig.PERMISSIVE, DecodeMonitor.SILENT, new BasicBodyFactory(),
            MessageContentExtractor.READ_TEXT_PARTS)
            .parseMessage(asStream(message));

        MessageContentExtractor extractor = new MessageContentExtractor();
        assertThat(extractor.extract(selectivelyDecoded))
            .isEqualTo(extractor.extract(fullyDecoded));
    }

    @Test
    void parseMessageShouldGiveAnEmptyBodyToTheSkippedPartsOnly() throws Exception {
        Message message = new SelectiveTextBodyParser(MimeConfig.PERMISSIVE, DecodeMonitor.SILENT, new BasicBodyFactory(),
            textPart -> !"text/csv".equals(textPart.part().getMimeType()))
            .parseMessage(asStream(multipart("mixed", "b", CSV, TEXT, CSV, HTML)));

        List<String> bodies = new ArrayList<>();
        for (var part : ((Multipart) message.getBody()).getBodyParts()) {
            bodies.add(part.getMimeType() + ":" + asString((TextBody) part.getBody()));
        }
        assertThat(bodies).containsExactly(
            "text/csv:",
            "text/plain:the text body=",
            "text/csv:",
            "text/html:<p>the html body</p>");
    }

    @Test
    void selectorShouldSeeThePartContext() throws Exception {
        List<String> seen = new ArrayList<>();
        new SelectiveTextBodyParser(MimeConfig.PERMISSIVE, DecodeMonitor.SILENT, new BasicBodyFactory(),
            textPart -> {
                seen.add(textPart.part().getMimeType() + " " + textPart.part().getDispositionType() + " "
                    + textPart.parentMimeType() + " " + textPart.inEmbeddedMessage() + " " + textPart.isRoot());
                return true;
            })
            .parseMessage(asStream(multipart("mixed", "a", CSV,
                multipart("alternative", "b", TEXT),
                "Content-Type: message/rfc822\r\n\r\nSubject: embedded\r\n" + HTML)));

        assertThat(seen).containsExactly(
            "text/csv attachment Optional[multipart/mixed] false false",
            "text/plain null Optional[multipart/alternative] false false",
            "text/html null Optional[message/rfc822] true false");
    }

    @Test
    void selectorShouldSeeTheRootOfASinglePartMessage() throws Exception {
        List<Boolean> roots = new ArrayList<>();
        new SelectiveTextBodyParser(MimeConfig.PERMISSIVE, DecodeMonitor.SILENT, new BasicBodyFactory(),
            textPart -> roots.add(textPart.isRoot() && textPart.parentMimeType().equals(Optional.empty())))
            .parseMessage(asStream(CSV));

        assertThat(roots).containsExactly(true);
    }

    private static ByteArrayInputStream asStream(String message) {
        return new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8));
    }

    private static String asString(TextBody body) throws IOException {
        return new String(body.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
}
