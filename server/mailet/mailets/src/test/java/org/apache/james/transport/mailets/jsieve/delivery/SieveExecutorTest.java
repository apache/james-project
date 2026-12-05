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

package org.apache.james.transport.mailets.jsieve.delivery;

import static org.apache.james.transport.mailets.jsieve.delivery.SieveExecutor.SIEVE_NOTIFICATION;
import static org.apache.mailet.base.MailAddressFixture.RECIPIENT1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import jakarta.mail.BodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;

import org.apache.james.core.builder.MimeMessageBuilder;
import org.apache.james.server.core.MailImpl;
import org.apache.james.transport.mailets.jsieve.ResourceLocator;
import org.apache.james.util.MimeMessageUtil;
import org.apache.james.vacation.api.NotificationRegistry;
import org.apache.mailet.base.AutomaticallySentMailDetector;
import org.apache.mailet.base.test.FakeMailContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SieveExecutorTest {
    SieveExecutor testee;
    FakeMailContext mailetContext;

    @BeforeEach
    void setUp() throws Exception {
        mailetContext = FakeMailContext.defaultContext();
        testee = SieveExecutor.builder()
            .mailetContext(mailetContext)
            .sievePoster(mock(SievePoster.class))
            .resourceLocator(mock(ResourceLocator.class))
            .notificationRegistry(mock(NotificationRegistry.class))
            .automaticallySentMailDetector(mock(AutomaticallySentMailDetector.class))
            .build();
    }

    @Test
    void handleFailureShouldSendAMailWithSieveNotificationAttribute() throws Exception {
        testee.handleFailure(RECIPIENT1, MailImpl.builder()
            .name("mymail")
            .sender("sender@localhost")
            .addRecipient(RECIPIENT1)
            .mimeMessage(MimeMessageBuilder
                .mimeMessageBuilder()
                .setSubject("test")
                .setText("this is the content"))
            .build(), new Exception());

        assertThat(mailetContext.getSentMails())
            .hasSize(1)
            .allSatisfy(sentMail -> assertThat(sentMail.getAttributes()).containsKey(SIEVE_NOTIFICATION));
    }

    @Test
    void handleFailureShouldSendANotificationWhenTheMessageHasNoSubject() throws Exception {
        testee.handleFailure(RECIPIENT1, MailImpl.builder()
            .name("mymail")
            .sender("sender@localhost")
            .addRecipient(RECIPIENT1)
            .mimeMessage(MimeMessageBuilder
                .mimeMessageBuilder()
                .setText("this is the content"))
            .build(), new Exception());

        assertThat(mailetContext.getSentMails())
            .hasSize(1)
            .allSatisfy(sentMail -> assertThat(sentMail.getAttributes()).containsKey(SIEVE_NOTIFICATION));
    }

    @Test
    void handleFailureShouldSendANotificationWhenTheMessageHasMalformedBodyHeaders() throws Exception {
        MimeMessage original = MimeMessageUtil.mimeMessageFromString(
            "Subject: hello\r\n" +
            "Content-Transfer-Encoding: x-unknown\r\n" +
            "Content-Disposition: inline:x\r\n" +
            "Content-ID: <original@localhost>\r\n" +
            "\r\n" +
            "body\r\n");

        testee.handleFailure(RECIPIENT1, MailImpl.builder()
            .name("mymail")
            .sender("sender@localhost")
            .addRecipient(RECIPIENT1)
            .mimeMessage(original)
            .build(), new Exception("boom"));

        assertThat(mailetContext.getSentMails())
            .hasSize(1)
            .allSatisfy(sentMail -> {
                MimeMessage notification = sentMail.getMsg();
                assertThat(notification.getSubject()).isEqualTo("[SIEVE ERROR] hello");
                assertThat(notification.getContent()).isInstanceOf(MimeMultipart.class);
                assertThat(notification.getHeader("Content-Disposition")).isNull();
                assertThat(notification.getHeader("Content-ID")).isNull();
                assertThat(notification.getEncoding()).isNotEqualTo("x-unknown");
            });
    }

    @Test
    void handleFailureShouldNotCarryTheLineBreaksOfTheSubjectIntoTheAttachedOriginalFileName() throws Exception {
        MimeMessage original = MimeMessageUtil.mimeMessageFromString(
            "Subject: =?us-ascii?Q?x=0D=0AContent-Type:_text/html;_x=3D?=\r\n" +
            "\r\n" +
            "body\r\n");

        testee.handleFailure(RECIPIENT1, MailImpl.builder()
            .name("mymail")
            .sender("sender@localhost")
            .addRecipient(RECIPIENT1)
            .mimeMessage(original)
            .build(), new Exception("boom"));

        MimeMessage notification = MimeMessageUtil.mimeMessageFromString(
            MimeMessageUtil.asString(mailetContext.getSentMails().get(0).getMsg()));
        BodyPart attachedOriginal = ((MimeMultipart) notification.getContent()).getBodyPart(1);
        assertThat(attachedOriginal.getHeader("Content-Type")).hasSize(1);
        assertThat(attachedOriginal.getContentType()).startsWith("message/rfc822");
        assertThat(attachedOriginal.getHeader("Content-Disposition")).hasSize(1);
        assertThat(attachedOriginal.getFileName()).isEqualTo("x  Content-Type: text/html; x=");
        assertThat(notification.getSubject()).isEqualTo("[SIEVE ERROR] x  Content-Type: text/html; x=");
    }
}
