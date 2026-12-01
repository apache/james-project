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

package org.apache.james.imap.encode;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.apache.james.imap.encode.base.ByteImapResponseWriter;
import org.apache.james.imap.encode.base.ImapResponseComposerImpl;
import org.apache.james.imap.message.response.MetadataResponse;
import org.apache.james.mailbox.model.MailboxAnnotation;
import org.apache.james.mailbox.model.MailboxAnnotationKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

class MetadataResponseEncoderTest {
    private static final MailboxAnnotationKey PRIVATE_KEY = new MailboxAnnotationKey("/private/comment");
    private static final MailboxAnnotationKey SHARED_KEY = new MailboxAnnotationKey("/shared/comment");

    private static final MailboxAnnotation PRIVATE_ANNOTATION = MailboxAnnotation.newInstance(PRIVATE_KEY, "My own comment");
    private static final MailboxAnnotation SHARED_ANNOTATION = MailboxAnnotation.newInstance(SHARED_KEY, "Shared comment");

    private ByteImapResponseWriter byteImapResponseWriter;
    private ImapResponseComposer composer;
    private MetadataResponseEncoder encoder;

    @BeforeEach
    void setUp() throws Exception {
        byteImapResponseWriter = new ByteImapResponseWriter();

        composer = new ImapResponseComposerImpl(byteImapResponseWriter, 1024);
        encoder = new MetadataResponseEncoder();
    }

    @Test
    void encodingShouldWellFormEmptyRequest() throws Exception {
        MetadataResponse response = new MetadataResponse(null, ImmutableList.of());

        encoder.encode(response, composer);
        composer.flush();

        assertThat(byteImapResponseWriter.getString()).isEqualTo("* METADATA \"\"\r\n");
    }

    @Test
    void encodingShouldWellFormWhenEmptyReturnedAnnotation() throws Exception {
        MetadataResponse response = new MetadataResponse("INBOX", ImmutableList.of());

        encoder.encode(response, composer);
        composer.flush();

        assertThat(byteImapResponseWriter.getString()).isEqualTo("* METADATA \"INBOX\"\r\n");
    }

    @Test
    void encodingShouldWellFormWhenOnlyOneReturnedAnnotation() throws Exception {
        MetadataResponse response = new MetadataResponse("INBOX", ImmutableList.of(PRIVATE_ANNOTATION));

        encoder.encode(response, composer);
        composer.flush();

        assertThat(byteImapResponseWriter.getString()).isEqualTo("* METADATA \"INBOX\" (/private/comment \"My own comment\")\r\n");
    }

    @Test
    void encodingShouldWellFormWhenManyReturnedAnnotations() throws Exception {
        MetadataResponse response = new MetadataResponse("INBOX", ImmutableList.of(PRIVATE_ANNOTATION, SHARED_ANNOTATION));
        encoder.encode(response, composer);
        composer.flush();

        assertThat(byteImapResponseWriter.getString()).isEqualTo("* METADATA \"INBOX\" (/private/comment \"My own comment\" /shared/comment \"Shared comment\")\r\n");
    }

    @Test
    void encodingShouldUseALiteralWhenValueHoldsLineBreaks() throws Exception {
        MetadataResponse response = new MetadataResponse("INBOX", ImmutableList.of(
            MailboxAnnotation.newInstance(PRIVATE_KEY, "two\r\nlines"),
            SHARED_ANNOTATION));

        encoder.encode(response, composer);
        composer.flush();

        // The test writer does not order literals with the buffered response: only check what is written
        assertThat(byteImapResponseWriter.getString())
            .contains("/private/comment {10}\r\n")
            .contains("two\r\nlines")
            .contains(" /shared/comment \"Shared comment\")\r\n");
    }

    @Test
    void encodingShouldKeepNonAsciiCharactersOfAValue() throws Exception {
        MetadataResponse response = new MetadataResponse("INBOX", ImmutableList.of(
            MailboxAnnotation.newInstance(PRIVATE_KEY, "Équipe RH"),
            SHARED_ANNOTATION));

        encoder.encode(response, composer);
        composer.flush();

        // The test writer does not order literals with the buffered response: only check what is written
        assertThat(new String(byteImapResponseWriter.getBytes(), StandardCharsets.UTF_8))
            .contains("/private/comment {10}\r\n")
            .contains("Équipe RH")
            .doesNotContain("?quipe")
            .contains(" /shared/comment \"Shared comment\")\r\n");
    }

    @Test
    void encodingShouldNotWriteNulInALiteral() throws Exception {
        MetadataResponse response = new MetadataResponse("INBOX", ImmutableList.of(MailboxAnnotation.newInstance(PRIVATE_KEY, "a\0\r\nb")));

        encoder.encode(response, composer);
        composer.flush();

        // The test writer does not order literals with the buffered response: only check what is written
        assertThat(byteImapResponseWriter.getString())
            .contains("/private/comment {5}\r\n")
            .contains("a \r\nb")
            .doesNotContain("\0");
    }

    @Test
    void encodingShouldWellFormWhenNilReturnedAnnotation() throws Exception {
        MetadataResponse response = new MetadataResponse("INBOX", ImmutableList.of(MailboxAnnotation.nil(PRIVATE_KEY)));

        encoder.encode(response, composer);
        composer.flush();

        assertThat(byteImapResponseWriter.getString()).isEqualTo("* METADATA \"INBOX\" ()\r\n");
    }
}
