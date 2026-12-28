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

package org.apache.james.imapserver.netty;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import java.util.Base64;
import java.util.stream.Stream;

import org.apache.commons.net.imap.IMAPClient;
import org.apache.commons.net.imap.IMAPReply;
import org.apache.james.core.Username;
import org.apache.james.mailbox.exception.MailboxException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import reactor.core.publisher.Mono;

class IMAPServerUnexpectedLoginFailureTest extends AbstractIMAPServerTest {
    private static final String INITIAL_RESPONSE = Base64.getEncoder()
        .encodeToString(("\0" + USER.asString() + "\0" + USER_PASS).getBytes(US_ASCII));

    static Stream<Exception> provisioningFailures() {
        return Stream.of(new RuntimeException("Backend timeout"), new MailboxException("Backend failure"));
    }

    private IMAPServer imapServer;
    private IMAPClient client;

    @BeforeEach
    void setUp() throws Exception {
        imapServer = createImapServer("imapServer.xml");
        client = new IMAPClient();
        client.setDefaultTimeout(10_000);
        client.connect("127.0.0.1", imapServer.getListenAddresses().get(0).getPort());
    }

    @AfterEach
    void tearDown() throws Exception {
        client.disconnect();
        imapServer.destroy();
    }

    @Test
    void authenticateShouldBeAnsweredNoWhenCheckingTheCredentialsFails() throws Exception {
        doThrow(new RuntimeException("Backend timeout"))
            .doCallRealMethod()
            .when(mailboxManager).authenticate(any(Username.class), any(String.class));

        assertThat(client.sendCommand("AUTHENTICATE PLAIN")).isEqualTo(IMAPReply.CONT);
        assertThat(client.sendData(INITIAL_RESPONSE)).isEqualTo(IMAPReply.NO);

        // The session is still not authenticated: the client can try again
        assertThat(client.sendCommand("AUTHENTICATE PLAIN")).isEqualTo(IMAPReply.CONT);
        assertThat(client.sendData(INITIAL_RESPONSE)).isEqualTo(IMAPReply.OK);
    }

    @ParameterizedTest
    @MethodSource("provisioningFailures")
    void authenticateShouldSucceedWhenProvisioningInboxFails(Exception failure) throws Exception {
        doReturn(Mono.error(failure)).when(mailboxManager).mailboxExists(any(), any());

        assertThat(client.sendCommand("AUTHENTICATE PLAIN")).isEqualTo(IMAPReply.CONT);
        assertThat(client.sendData(INITIAL_RESPONSE)).isEqualTo(IMAPReply.OK);
        assertThat(client.sendCommand("NAMESPACE")).isEqualTo(IMAPReply.OK);
    }

    @ParameterizedTest
    @MethodSource("provisioningFailures")
    void authenticateWithAnInitialResponseShouldSucceedWhenProvisioningInboxFails(Exception failure) throws Exception {
        doReturn(Mono.error(failure)).when(mailboxManager).mailboxExists(any(), any());

        assertThat(client.sendCommand("AUTHENTICATE PLAIN " + INITIAL_RESPONSE)).isEqualTo(IMAPReply.OK);
        assertThat(client.sendCommand("NAMESPACE")).isEqualTo(IMAPReply.OK);
    }

    @ParameterizedTest
    @MethodSource("provisioningFailures")
    void loginShouldSucceedWhenProvisioningInboxFails(Exception failure) throws Exception {
        doReturn(Mono.error(failure)).when(mailboxManager).mailboxExists(any(), any());

        assertThat(client.login(USER.asString(), USER_PASS)).isTrue();
        assertThat(client.sendCommand("NAMESPACE")).isEqualTo(IMAPReply.OK);
    }
}
