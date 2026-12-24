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

package org.apache.james.transport.matchers.dlp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.regex.Pattern;

import jakarta.mail.MessagingException;

import org.apache.james.dlp.api.DLPConfigurationItem.Id;
import org.apache.james.util.MimeMessageUtil;
import org.apache.mailet.Mail;
import org.apache.mailet.base.test.FakeMail;
import org.junit.jupiter.api.Test;

class DlpDomainRulesTest {

    private static final Pattern PATTERN_1 = Pattern.compile("1");
    private static final Pattern PATTERN_2 = Pattern.compile("2");

    @Test
    void builderShouldThrowWhenDuplicateIds() {
        assertThatThrownBy(() -> DlpDomainRules.builder()
                .senderRule(Id.of("1"), PATTERN_1)
                .senderRule(Id.of("1"), PATTERN_2)
                .build())
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void builderShouldNotThrowWhenDuplicateIdsOnDifferentTypes() {
        assertThatCode(() -> DlpDomainRules.builder()
                .senderRule(Id.of("1"), PATTERN_1)
                .contentRule(Id.of("1"), PATTERN_2)
                .build())
            .doesNotThrowAnyException();
    }


    @Test
    void builderShouldNotThrowWhenEmpty() {
        assertThatCode(() -> DlpDomainRules.builder().build())
            .doesNotThrowAnyException();
    }

    private static String nestedMessage(int depth) {
        StringBuilder message = new StringBuilder("Subject: deep\r\nMIME-Version: 1.0\r\n");
        for (int i = 0; i < depth; i++) {
            message.append("Content-Type: multipart/mixed; boundary=b").append(i)
                .append("\r\n\r\n--b").append(i).append("\r\n");
        }
        message.append("Content-Type: text/plain\r\n\r\nmatch 1\r\n");
        for (int i = depth - 1; i >= 0; i--) {
            message.append("--b").append(i).append("--\r\n");
        }
        return message.toString();
    }

    private static DlpDomainRules contentRule() {
        return DlpDomainRules.builder()
            .contentRule(Id.of("1"), PATTERN_1)
            .build();
    }

    @Test
    void contentRuleShouldFailWhenMultipartsAreDeeplyNested() throws Exception {
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(nestedMessage(10_000)));

        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertThatThrownBy(() -> contentRule().match(mail)).hasRootCauseInstanceOf(MessagingException.class));
    }

    @Test
    void contentRuleShouldFailWhenAttachedMessagesAreDeeplyNested() throws Exception {
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(
            "Content-Type: message/rfc822\r\n\r\n".repeat(10_000) + "Content-Type: text/plain\r\n\r\nmatch 1\r\n"));

        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertThatThrownBy(() -> contentRule().match(mail)).hasRootCauseInstanceOf(MessagingException.class));
    }

    @Test
    void contentRuleShouldMatchWithinReasonablyNestedMultiparts() throws Exception {
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(nestedMessage(32)));

        assertThat(contentRule().match(mail)).contains(Id.of("1"));
    }

    @Test
    void contentRuleShouldMatchTheSiblingOfDeeplyNestedMultiparts() throws Exception {
        String deepMessage = nestedMessage(10_000);
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString("Content-Type: multipart/mixed; boundary=top\r\n\r\n" +
            "--top\r\n" +
            deepMessage.substring(deepMessage.indexOf("Content-Type")) +
            "--top\r\n" +
            "Content-Type: text/plain\r\n\r\n" +
            "match 1\r\n" +
            "--top--\r\n"));

        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertThat(contentRule().match(mail)).contains(Id.of("1")));
    }

    @Test
    void contentRuleShouldMatchWithinReasonablyNestedAttachedMessages() throws Exception {
        String message = nestedMessage(32)
            .replaceAll("(--b\\d+\r\n)", "$1Content-Type: message/rfc822\r\n\r\n");
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(message));

        assertThat(contentRule().match(mail)).contains(Id.of("1"));
    }
}
