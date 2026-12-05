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

package org.apache.james.server.core;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.util.Properties;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;

import org.junit.jupiter.api.Test;

class SubmittedHeaderFieldsTest {
    private static MimeMessage message(String headers) throws Exception {
        return new MimeMessage(Session.getInstance(new Properties()),
            new ByteArrayInputStream((headers + "Subject: test\r\n\r\nbody\r\n").getBytes(UTF_8)));
    }

    @Test
    void severalFromFieldsShouldBeRefused() throws Exception {
        assertThat(SubmittedHeaderFields.violation(message("From: bob@domain.tld\r\nFrom: ceo@domain.tld\r\n")))
            .contains(SubmittedHeaderFields.Violation.SEVERAL_FROM);
    }

    @Test
    void severalSenderFieldsShouldBeRefused() throws Exception {
        assertThat(SubmittedHeaderFields.violation(message("From: bob@domain.tld\r\nSender: bob@domain.tld\r\nSender: ceo@domain.tld\r\n")))
            .contains(SubmittedHeaderFields.Violation.SEVERAL_SENDER);
    }

    @Test
    void aFieldNameHoldingACommentShouldBeRefused() throws Exception {
        assertThat(SubmittedHeaderFields.violation(message("From: bob@domain.tld\r\nFrom(x): ceo@domain.tld\r\n")))
            .contains(SubmittedHeaderFields.Violation.INVALID_FIELD_NAME);
    }

    @Test
    void aSenderFieldNameHoldingACommentShouldBeRefused() throws Exception {
        assertThat(SubmittedHeaderFields.violation(message("From: bob@domain.tld\r\nSen(x)der: ceo@domain.tld\r\n")))
            .contains(SubmittedHeaderFields.Violation.INVALID_FIELD_NAME);
    }

    @Test
    void otherFieldNamesHoldingParenthesesShouldBeAccepted() throws Exception {
        assertThat(SubmittedHeaderFields.violation(message("From: bob@domain.tld\r\nX-Trace(v2): value\r\n")))
            .isEmpty();
    }

    @Test
    void aSpaceBeforeTheColonShouldBeRefused() throws Exception {
        assertThat(SubmittedHeaderFields.violation(message("From: bob@domain.tld\r\nFrom : ceo@domain.tld\r\n")))
            .isPresent();
    }

    @Test
    void aSenderFieldHiddenByABareCarriageReturnShouldBeRefused() throws Exception {
        MimeMessage message = new MimeMessageWrapper(MimeMessageInputStreamSource.create("test", new ByteArrayInputStream((
            "To: carol@other.tld\r\nFrom: bob@domain.tld\r\nX-Note: a\r\r\nSender: eve@other.tld\r\nSubject: hello\r\n\r\nhi\r\n")
            .getBytes(UTF_8))));

        assertThat(SubmittedHeaderFields.violation(message))
            .contains(SubmittedHeaderFields.Violation.BARE_CARRIAGE_RETURN);
    }

    @Test
    void aBareCarriageReturnShouldBeRefusedOnceTheMessageIsParsed() throws Exception {
        MimeMessageWrapper message = new MimeMessageWrapper(MimeMessageInputStreamSource.create("test", new ByteArrayInputStream((
            "To: carol@other.tld\r\nFrom: bob@domain.tld\r\nX-Note: a\r\r\nSender: eve@other.tld\r\nSubject: hello\r\n\r\nhi\r\n")
            .getBytes(UTF_8))));
        message.getContent();

        assertThat(SubmittedHeaderFields.violation(message))
            .contains(SubmittedHeaderFields.Violation.BARE_CARRIAGE_RETURN);
    }

    @Test
    void aBareCarriageReturnRemovedWithItsHeaderShouldBeAccepted() throws Exception {
        MimeMessageWrapper message = new MimeMessageWrapper(MimeMessageInputStreamSource.create("test", new ByteArrayInputStream((
            "To: carol@other.tld\r\nFrom: bob@domain.tld\r\nX-Note: a\r b\r\nSubject: hello\r\n\r\nhi\r\n")
            .getBytes(UTF_8))));
        message.removeHeader("X-Note");

        assertThat(SubmittedHeaderFields.violation(message))
            .isEmpty();
    }

    @Test
    void aSingleFromAndSenderShouldBeAccepted() throws Exception {
        assertThat(SubmittedHeaderFields.violation(message("From: bob@domain.tld\r\nSender: bob@domain.tld\r\nX-Custom_Header.1: value\r\n")))
            .isEmpty();
    }
}
