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

package org.apache.james.transport.mailets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;

import jakarta.mail.MessagingException;

import org.apache.james.util.MimeMessageUtil;
import org.apache.mailet.Mail;
import org.apache.mailet.base.test.FakeMail;
import org.apache.mailet.base.test.FakeMailetConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClassifyBounceTest {
    private static final String HEADER = "X-Bounce";

    private ClassifyBounce mailet;

    @BeforeEach
    void setUp() throws Exception {
        mailet = new ClassifyBounce();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("headerName", HEADER)
            .build());
    }

    private static String nestedMessage(int depth, boolean attachedMessages) {
        StringBuilder message = new StringBuilder("Subject: deep\r\nMIME-Version: 1.0\r\n");
        for (int i = 0; i < depth; i++) {
            message.append("Content-Type: multipart/mixed; boundary=b").append(i)
                .append("\r\n\r\n--b").append(i).append("\r\n");
            if (attachedMessages) {
                message.append("Content-Type: message/rfc822\r\n\r\n");
            }
        }
        message.append("Content-Type: text/plain\r\n\r\naccount is full\r\n");
        for (int i = depth - 1; i >= 0; i--) {
            message.append("--b").append(i).append("--\r\n");
        }
        return message.toString();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void serviceShouldFailWhenPartsAreDeeplyNested(boolean attachedMessages) throws Exception {
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(nestedMessage(10_000, attachedMessages)));

        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertThatThrownBy(() -> mailet.service(mail)).isInstanceOf(MessagingException.class));
    }

    @Test
    void serviceShouldClassifyReasonablyNestedParts() throws Exception {
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(nestedMessage(32, true)));

        mailet.service(mail);

        assertThat(mail.getMessage().getHeader(HEADER)).containsExactly("Mailbox full");
    }
}
