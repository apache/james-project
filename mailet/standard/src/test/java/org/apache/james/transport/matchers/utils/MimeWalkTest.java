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

package org.apache.james.transport.matchers.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;

import jakarta.mail.MessagingException;

import org.apache.james.util.MimeMessageUtil;
import org.apache.mailet.Mail;
import org.apache.mailet.base.test.FakeMail;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class MimeWalkTest {

    @Nested
    class ConfigurationTest {
        @Test
        void shouldSupportDebugMode() {
            assertThat(MimeWalk.Configuration.parse("-d test.txt").isDebug()).isTrue();
        }

        @Test
        void debugModeShouldBeFalseByDefault() {
            assertThat(MimeWalk.Configuration.parse("test.txt").isDebug()).isFalse();
        }

        @Test
        void shouldSupportUnzipMode() {
            assertThat(MimeWalk.Configuration.parse("-z test.txt").unzipIsRequested()).isTrue();
        }

        @Test
        void unzipModeShouldBeFalseByDefault() {
            assertThat(MimeWalk.Configuration.parse("test.txt").unzipIsRequested()).isFalse();
        }
    }

    private static String nestedMessage(int depth) {
        StringBuilder message = new StringBuilder("Subject: deep\r\nMIME-Version: 1.0\r\n");
        for (int i = 0; i < depth; i++) {
            message.append("Content-Type: multipart/mixed; boundary=b").append(i)
                .append("\r\n\r\n--b").append(i).append("\r\n");
        }
        message.append("Content-Type: application/pdf\r\n\r\nhello\r\n");
        for (int i = depth - 1; i >= 0; i--) {
            message.append("--b").append(i).append("--\r\n");
        }
        return message.toString();
    }

    private static MimeWalk pdfWalk() {
        return new MimeWalk(MimeWalk.Configuration.DEFAULT, part -> part.isMimeType("application/pdf"));
    }

    @Test
    void matchMailShouldFailWhenMultipartsAreDeeplyNested() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient("to@james.org")
            .mimeMessage(MimeMessageUtil.mimeMessageFromString(nestedMessage(10_000)))
            .build();

        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertThatThrownBy(() -> pdfWalk().matchMail(mail)).isInstanceOf(MessagingException.class));
    }

    @Test
    void matchMailShouldStillMatchTheSiblingOfDeeplyNestedMultiparts() throws Exception {
        String deepMessage = nestedMessage(10_000);
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient("to@james.org")
            .mimeMessage(MimeMessageUtil.mimeMessageFromString("Content-Type: multipart/mixed; boundary=top\r\n\r\n" +
                "--top\r\n" +
                deepMessage.substring(deepMessage.indexOf("Content-Type")) +
                "--top\r\n" +
                "Content-Type: application/pdf\r\n\r\n" +
                "hello\r\n" +
                "--top--\r\n"))
            .build();

        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertThat(pdfWalk().matchMail(mail)).isEqualTo(mail.getRecipients()));
    }

    @Test
    void matchMailShouldMatchWithinReasonablyNestedMultiparts() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient("to@james.org")
            .mimeMessage(MimeMessageUtil.mimeMessageFromString(nestedMessage(32)))
            .build();

        assertThat(pdfWalk().matchMail(mail)).isEqualTo(mail.getRecipients());
    }
}
