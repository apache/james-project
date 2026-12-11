/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information       *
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

import static org.apache.james.jmap.JMAPTestingConstants.LOCALHOST_IP;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.stream.Stream;

import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.model.MailboxPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;


import reactor.core.publisher.Mono;

/**
 * A command pipelined behind one that changes the state of the session (LOGIN, AUTHENTICATE, SELECT, CLOSE...) is
 * decoded before that change: whether it is valid in that state is decided when it is processed, in the new state.
 */
class IMAPServerPipelinedStateChangeTest extends AbstractIMAPServerTest {
    private static final String LOGIN = "t1 LOGIN " + USER.asString() + " " + USER_PASS + "\r\n";
    private static final String AUTHENTICATE = "t1 AUTHENTICATE PLAIN "
        + Base64.getEncoder().encodeToString(("\0" + USER.asString() + "\0" + USER_PASS).getBytes(StandardCharsets.UTF_8)) + "\r\n";
    private static final String FAILED_LOGIN = "t1 LOGIN " + USER.asString() + " wrong\r\n";
    private static final String SELECT = "t2 SELECT INBOX\r\n";

    private IMAPServer imapServer;
    private SocketChannel clientConnection;
    private MailboxSession mailboxSession;

    @BeforeEach
    void beforeEach() throws Exception {
        imapServer = createImapServer("imapServerCompress.xml");
        int port = imapServer.getListenAddresses().get(0).getPort();
        mailboxSession = memoryIntegrationResources.getMailboxManager().createSystemSession(USER);
        memoryIntegrationResources.getMailboxManager().createMailbox(MailboxPath.inbox(USER), mailboxSession);
        memoryIntegrationResources.getMailboxManager().getMailbox(MailboxPath.inbox(USER), mailboxSession)
            .appendMessage(MessageManager.AppendCommand.builder().build(SMALL_MESSAGE), mailboxSession);

        clientConnection = SocketChannel.open();
        clientConnection.connect(new InetSocketAddress(LOCALHOST_IP, port));
        readBytes(clientConnection);
    }

    @AfterEach
    void tearDown() throws Exception {
        clientConnection.close();
        imapServer.destroy();
    }

    static Stream<Arguments> authenticatedStateCommands() {
        return Stream.of(
            "SELECT INBOX",
            "EXAMINE INBOX",
            "CREATE created",
            "DELETE other",
            "RENAME other renamed",
            "SUBSCRIBE INBOX",
            "UNSUBSCRIBE INBOX",
            "LIST \"\" \"*\"",
            "LSUB \"\" \"*\"",
            "STATUS INBOX (MESSAGES)",
            "NAMESPACE",
            "ENABLE UTF8=ACCEPT",
            "GETQUOTAROOT INBOX",
            "GETACL INBOX",
            "MYRIGHTS INBOX",
            "LISTRIGHTS INBOX " + USER.asString(),
            "GETMETADATA INBOX /private/comment",
            "SETMETADATA INBOX (/private/comment \"value\")",
            "APPEND INBOX {4+}\r\nBODY")
            .flatMap(command -> Stream.of(Arguments.of(LOGIN, command), Arguments.of(AUTHENTICATE, command)));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("authenticatedStateCommands")
    void anAuthenticatedStateCommandPipelinedBehindTheAuthenticationShouldSucceed(String authentication, String command) throws Exception {
        memoryIntegrationResources.getMailboxManager().createMailbox(MailboxPath.forUser(USER, "other"), mailboxSession);

        String responses = send(authentication + "t2 " + command + "\r\nt3 NOOP\r\n", "t3 OK");

        assertInOrder(responses, "t1 OK", "t2 OK");
    }

    static Stream<Arguments> selectedStateCommands() {
        return Stream.of(
            "FETCH 1 (FLAGS)",
            "UID FETCH 1:* (FLAGS)",
            "SEARCH ALL",
            "UID SEARCH ALL",
            "STORE 1 +FLAGS (\\Seen)",
            "COPY 1 INBOX",
            "MOVE 1 INBOX",
            "EXPUNGE",
            "CHECK",
            "UNSELECT",
            "CLOSE")
            .map(Arguments::of);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("selectedStateCommands")
    void aSelectedStateCommandPipelinedBehindLoginAndSelectShouldSucceed(String command) throws Exception {
        String responses = send(LOGIN + SELECT + "t3 " + command + "\r\nt4 NOOP\r\n", "t4 OK");

        assertInOrder(responses, "t1 OK", "t2 OK", "t3 OK");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("selectedStateCommands")
    void aSelectedStateCommandPipelinedBehindASelectShouldSucceed(String command) throws Exception {
        send(LOGIN, "t1 OK");

        String responses = send(SELECT + "t3 " + command + "\r\nt4 NOOP\r\n", "t4 OK");

        assertInOrder(responses, "t2 OK", "t3 OK");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("selectedStateCommands")
    void aSelectedStateCommandPipelinedBehindACloseShouldBeRejected(String command) throws Exception {
        send(LOGIN, "t1 OK");
        send(SELECT, "t2 OK");

        String responses = send("t3 CLOSE\r\nt4 " + command + "\r\nt5 NOOP\r\n", "t5 OK");

        assertInOrder(responses, "t3 OK", rejection("t4", command));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("selectedStateCommands")
    void aSelectedStateCommandPipelinedBehindAnUnselectShouldBeRejected(String command) throws Exception {
        send(LOGIN, "t1 OK");
        send(SELECT, "t2 OK");

        String responses = send("t3 UNSELECT\r\nt4 " + command + "\r\nt5 NOOP\r\n", "t5 OK");

        assertInOrder(responses, "t3 OK", rejection("t4", command));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("authenticatedStateCommands")
    void anAuthenticatedStateCommandPipelinedBehindAFailedLoginShouldBeRejected(String ignored, String command) throws Exception {
        String responses = send(FAILED_LOGIN + "t2 " + command + "\r\nt3 NOOP\r\n", "t3 OK");

        assertInOrder(responses, "t1 NO", "t2 NO");
    }

    @Test
    void createPipelinedBehindLoginShouldDropTheTrailingDelimiter() throws Exception {
        String responses = send(LOGIN + "t2 CREATE created.\r\nt3 NOOP\r\n", "t3 OK");

        assertThat(responses).contains("t2 OK");
        assertThat(Mono.from(memoryIntegrationResources.getMailboxManager().mailboxExists(MailboxPath.forUser(USER, "created"), mailboxSession)).block())
            .isTrue();
    }

    @Test
    void createMadeOfDelimitersOnlyShouldBeRejected() throws Exception {
        String responses = send(LOGIN + "t2 CREATE ..\r\nt3 NOOP\r\n", "t3 OK");

        assertThat(responses).contains("t2 BAD");
    }

    @Test
    void compressShouldBeRejectedBeforeAuthentication() throws Exception {
        String responses = send("t1 COMPRESS DEFLATE\r\nt2 NOOP\r\n", "t2 OK");

        assertThat(responses).contains("t1 NO");
    }

    @Test
    void anAuthenticatedStateCommandShouldBeRejectedBeforeAuthentication() throws Exception {
        String responses = send("t1 SELECT INBOX\r\nt2 NOOP\r\n", "t2 OK");

        assertThat(responses).contains("t1 NO");
    }

    @Test
    void loginPipelinedBehindLoginShouldBeRejected() throws Exception {
        String responses = send(LOGIN + "t2 LOGIN " + USER.asString() + " " + USER_PASS + "\r\nt3 NOOP\r\n", "t3 OK");

        assertInOrder(responses, "t1 OK", "t2 NO");
    }

    private String send(String commands, String lastResponse) throws Exception {
        clientConnection.write(ByteBuffer.wrap(commands.getBytes(StandardCharsets.UTF_8)));
        StringBuilder responses = new StringBuilder();
        while (responses.indexOf(lastResponse) < 0) {
            responses.append(new String(readBytes(clientConnection), StandardCharsets.UTF_8).replace("\u0000", ""));
        }
        return responses.toString();
    }

    // RFC 3691: UNSELECT without a selected mailbox is a BAD
    private static String rejection(String tag, String command) {
        return tag + (command.equals("UNSELECT") ? " BAD" : " NO");
    }

    // Each command is answered before the next one runs (RFC 9051 section 5.5)
    private void assertInOrder(String responses, String... expected) {
        int position = -1;
        for (String response : expected) {
            int next = responses.indexOf(response);
            assertThat(next)
                .describedAs("%s after the previous responses in%n%s", response, responses)
                .isGreaterThan(position);
            position = next;
        }
    }
}
