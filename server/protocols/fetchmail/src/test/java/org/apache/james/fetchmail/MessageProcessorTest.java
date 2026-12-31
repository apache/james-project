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

package org.apache.james.fetchmail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Properties;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;

import org.apache.james.core.MailAddress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.base.Strings;

class MessageProcessorTest {
    private static final int HEADER_LINES = 150;
    private static final int HEADER_LINE_LENGTH = 900;

    private Session session;
    private Account account;

    @BeforeEach
    void setUp() throws Exception {
        // As the Spring application does
        Properties properties = new Properties();
        properties.setProperty("mail.mime.address.strict", "false");
        session = Session.getInstance(properties);

        ParsedConfiguration configuration = mock(ParsedConfiguration.class);
        when(configuration.getFetchTaskName()).thenReturn("task");
        when(configuration.getDefaultDomainName()).thenReturn("default.tld");
        when(configuration.isLeaveRecipientNotFound()).thenReturn(true);
        account = new Account(0, configuration, "user", "password", "recipient@domain.tld", false, "", session);
    }

    @Test
    void getSenderShouldReadTheFromHeader() throws Exception {
        assertThat(testee("From: Bob <bob@domain.tld>\r\n").getSender())
            .isEqualTo(new MailAddress("bob@domain.tld"));
    }

    @Test
    void getSenderShouldReadTheSenderHeaderWhenNoFrom() throws Exception {
        assertThat(testee("Sender: Bob <bob@domain.tld>\r\n").getSender())
            .isEqualTo(new MailAddress("bob@domain.tld"));
    }

    @Test
    void getSenderShouldCompleteAMissingDomain() throws Exception {
        assertThat(testee("From: bob\r\n").getSender())
            .isEqualTo(new MailAddress("bob@default.tld"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"To", "Cc", "Bcc"})
    void getIntendedRecipientShouldReadTheSoleRecipient(String header) throws Exception {
        assertThat(testee(header + ": Bob <bob@domain.tld>\r\n").getIntendedRecipient())
            .isEqualTo(new MailAddress("bob@domain.tld"));
    }

    @Test
    void getIntendedRecipientShouldReturnNullWhenSeveralRecipients() throws Exception {
        assertThat(testee("To: bob@domain.tld\r\nCc: alice@domain.tld\r\n").getIntendedRecipient())
            .isNull();
    }

    @Test
    void getIntendedRecipientShouldReturnNullWhenNoRecipient() throws Exception {
        assertThat(testee("From: bob@domain.tld\r\n").getIntendedRecipient())
            .isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"(", "<", "\"", "[", "a:"})
    @Timeout(120)
    void longHeadersShouldBeReadQuickly(String token) throws Exception {
        String value = Strings.repeat(Strings.repeat(token, HEADER_LINE_LENGTH / token.length()) + "\r\n ", HEADER_LINES) + "end\r\n";
        MessageProcessor testee = testee("From: " + value + "To: " + value + "Cc: " + value);

        long start = System.nanoTime();
        // The addresses can be refused, only the time matters
        assertThatCode(() -> {
            ignoreFailure(testee::getSender);
            ignoreFailure(testee::getIntendedRecipient);
            testee.rejectRecipientNotFound();
        }).doesNotThrowAnyException();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }

    private interface Reading {
        Object read() throws Exception;
    }

    private void ignoreFailure(Reading reading) {
        try {
            reading.read();
        } catch (Exception e) {
            // Expected for a malformed address
        }
    }

    private MessageProcessor testee(String headers) throws Exception {
        return new MessageProcessor(new MimeMessage(session,
            new ByteArrayInputStream((headers + "\r\nbody\r\n").getBytes(StandardCharsets.US_ASCII))), account);
    }
}
