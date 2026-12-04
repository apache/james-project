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

package org.apache.james.smtpserver;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Base64;

import org.apache.commons.net.smtp.SMTPClient;
import org.apache.james.core.Username;
import org.apache.mailet.Mail;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DelegatedSenderHookIntegrationTest {
    private static final Username BOB = Username.of("bob@example.local");
    private static final Username ALICE = Username.of("alice@example.local");
    private static final Username CEDRIC = Username.of("cedric@example.local");
    private static final String PASSWORD = "secret";
    private static final String RECIPIENT = "rcpt@example.com";

    private final SMTPServerTestSystem testSystem = new SMTPServerTestSystem();

    @BeforeEach
    void setUp() throws Exception {
        testSystem.setUp("smtpserver-delegated-sender.xml");
        testSystem.usersRepository.addUser(BOB, PASSWORD);
        testSystem.usersRepository.addUser(ALICE, PASSWORD);
        testSystem.usersRepository.addUser(CEDRIC, PASSWORD);
    }

    @AfterEach
    void tearDown() {
        testSystem.smtpServer.destroy();
    }

    // authorizationId: the delegator, authenticationId: the delegatee
    private SMTPClient authenticate(Username authorizationId, Username authenticationId) throws IOException {
        SMTPClient smtpProtocol = new SMTPClient();
        InetSocketAddress bindedAddress = testSystem.getBindedAddress();
        smtpProtocol.connect(bindedAddress.getAddress().getHostAddress(), bindedAddress.getPort());
        smtpProtocol.sendCommand("EHLO localhost");
        smtpProtocol.sendCommand("AUTH PLAIN");
        smtpProtocol.sendCommand(Base64.getEncoder().encodeToString(
            (authorizationId.asString() + "\0" + authenticationId.asString() + "\0" + PASSWORD).getBytes(UTF_8)));
        assertThat(smtpProtocol.getReplyCode())
            .as("authenticated")
            .isEqualTo(235);
        return smtpProtocol;
    }

    private void sendAsBob(SMTPClient smtpProtocol, String headers) throws IOException {
        smtpProtocol.setSender(BOB.asString());
        smtpProtocol.addRecipient(RECIPIENT);
        smtpProtocol.sendShortMessageData("From: " + BOB.asString() + "\r\n" + headers + "Subject: test\r\n\r\nTest body\r\n");
    }

    private void restrictAliceToSendingOnBehalfOfBob() {
        testSystem.delegatedSendAs.setSendAs(BOB, ALICE, false).block();
    }

    private String[] senderOfTheQueuedMail(SMTPClient smtpProtocol) throws Exception {
        assertThat(smtpProtocol.getReplyCode())
            .as(smtpProtocol.getReplyString())
            .isEqualTo(250);
        Mail mail = testSystem.queue.getLastMail();
        assertThat(mail).isNotNull();
        return mail.getMessage().getHeader("Sender");
    }

    private void assertRejected(SMTPClient smtpProtocol, int code) {
        assertThat(smtpProtocol.getReplyCode())
            .as(smtpProtocol.getReplyString())
            .isEqualTo(code);
        assertThat(testSystem.queue.getLastMail()).isNull();
    }

    @Test
    void shouldNotAddSenderWhenNotDelegated() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        SMTPClient smtpProtocol = authenticate(BOB, BOB);

        sendAsBob(smtpProtocol, "");

        assertThat(senderOfTheQueuedMail(smtpProtocol)).isNull();
    }

    @Test
    void shouldNotAddSenderWhenTheDelegateeCanSendAsTheDelegator() throws Exception {
        SMTPClient smtpProtocol = authenticate(BOB, ALICE);

        sendAsBob(smtpProtocol, "");

        assertThat(senderOfTheQueuedMail(smtpProtocol)).isNull();
    }

    @Test
    void shouldAddTheDelegateeAsSenderWhenRestrictedToSendingOnBehalf() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        SMTPClient smtpProtocol = authenticate(BOB, ALICE);

        sendAsBob(smtpProtocol, "");

        assertThat(senderOfTheQueuedMail(smtpProtocol)).containsExactly(ALICE.asString());
    }

    @Test
    void shouldKeepTheSenderNamingTheDelegatee() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        SMTPClient smtpProtocol = authenticate(BOB, ALICE);

        sendAsBob(smtpProtocol, "Sender: Alice <" + ALICE.asString() + ">\r\n");

        assertThat(senderOfTheQueuedMail(smtpProtocol)).containsExactly("Alice <" + ALICE.asString() + ">");
    }

    @Test
    void shouldRejectASenderNamingSomeoneElse() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        SMTPClient smtpProtocol = authenticate(BOB, ALICE);

        sendAsBob(smtpProtocol, "Sender: " + BOB.asString() + "\r\n");

        assertRejected(smtpProtocol, 550);
    }

    @Test
    void shouldRejectSeveralSenders() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        SMTPClient smtpProtocol = authenticate(BOB, ALICE);

        sendAsBob(smtpProtocol, "Sender: " + ALICE.asString() + ", " + BOB.asString() + "\r\n");

        assertRejected(smtpProtocol, 550);
    }

    @Test
    void shouldRejectSeveralSenderFields() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        SMTPClient smtpProtocol = authenticate(BOB, ALICE);

        sendAsBob(smtpProtocol, "Sender: " + ALICE.asString() + "\r\nSender: " + BOB.asString() + "\r\n");

        assertRejected(smtpProtocol, 550);
    }

    @Test
    void shouldRejectSeveralSenderFieldsNamingTheDelegatee() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        SMTPClient smtpProtocol = authenticate(BOB, ALICE);

        sendAsBob(smtpProtocol, "Sender: " + ALICE.asString() + "\r\nSender: " + ALICE.asString() + "\r\n");

        assertRejected(smtpProtocol, 550);
    }

    @Test
    void shouldNotAddSenderOnceTheRestrictionIsLifted() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        testSystem.delegatedSendAs.setSendAs(BOB, ALICE, true).block();
        SMTPClient smtpProtocol = authenticate(BOB, ALICE);

        sendAsBob(smtpProtocol, "");

        assertThat(senderOfTheQueuedMail(smtpProtocol)).isNull();
    }

    @Test
    void restrictingADelegateeShouldNotRestrictOtherDelegatees() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        SMTPClient smtpProtocol = authenticate(BOB, CEDRIC);

        sendAsBob(smtpProtocol, "");

        assertThat(senderOfTheQueuedMail(smtpProtocol)).isNull();
    }

    @Test
    void shouldTemporarilyRejectWhenTheDelegationCannotBeChecked() throws Exception {
        testSystem.delegatedSendAs.fail();
        SMTPClient smtpProtocol = authenticate(BOB, ALICE);

        sendAsBob(smtpProtocol, "");

        assertRejected(smtpProtocol, 451);
    }
}
