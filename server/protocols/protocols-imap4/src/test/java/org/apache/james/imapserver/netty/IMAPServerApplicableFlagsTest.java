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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import jakarta.mail.Flags;

import org.apache.james.mailbox.ApplicableFlagBuilder;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.utils.TestIMAPClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;

class IMAPServerApplicableFlagsTest extends AbstractIMAPServerTest {
    private static final int MESSAGES = 160;
    private static final int USER_FLAGS_PER_MESSAGE = 128;
    private static final ImmutableList<String> REGISTERED_KEYWORDS = ImmutableList.of("$Forwarded", "$Junk", "$MDNSent", "$NotJunk", "$Phishing");

    @RegisterExtension
    public TestIMAPClient otherClient = new TestIMAPClient();

    private IMAPServer imapServer;
    private MessageManager inbox;
    private MailboxSession session;

    @BeforeEach
    void beforeEach() throws Exception {
        imapServer = createImapServer("imapServer.xml");
        session = mailboxManager.createSystemSession(USER);
        mailboxManager.createMailbox(MailboxPath.inbox(USER), session);
        inbox = mailboxManager.getMailbox(MailboxPath.inbox(USER), session);

        int port = imapServer.getListenAddresses().getFirst().getPort();
        testIMAPClient.connect("127.0.0.1", port).login(USER.asString(), USER_PASS);
        otherClient.connect("127.0.0.1", port).login(USER.asString(), USER_PASS);
    }

    @AfterEach
    void tearDown() {
        imapServer.destroy();
    }

    // All these names have the same hash code
    private String userFlag(int i) {
        return IntStream.range(0, 15)
            .mapToObj(bit -> (i >> bit & 1) == 0 ? "a~" : "b_")
            .collect(Collectors.joining());
    }

    private void appendMessages() throws Exception {
        for (int message = 0; message < MESSAGES; message++) {
            Flags flags = new Flags();
            IntStream.range(message * USER_FLAGS_PER_MESSAGE, (message + 1) * USER_FLAGS_PER_MESSAGE)
                .mapToObj(this::userFlag)
                .forEach(flags::add);
            inbox.appendMessage(MessageManager.AppendCommand.builder()
                .withFlags(flags)
                .build(SMALL_MESSAGE), session);
        }
    }

    @Test
    @Timeout(120)
    void mailboxWithManyUserFlagsShouldBeSelectable() throws Exception {
        appendMessages();

        assertThat(testIMAPClient.sendCommand("SELECT INBOX"))
            .contains("* " + MESSAGES + " EXISTS")
            .contains("OK [READ-WRITE] SELECT completed.");
        assertThat(testIMAPClient.sendCommand("SEARCH KEYWORD " + userFlag(MESSAGES * USER_FLAGS_PER_MESSAGE - 1)))
            .contains("* SEARCH " + MESSAGES + "\r\n");
    }

    @Test
    @Timeout(120)
    void selectedMailboxShouldReceiveMessagesWithManyUserFlags() throws Exception {
        otherClient.sendCommand("SELECT INBOX");

        appendMessages();

        assertThat(otherClient.sendCommand("NOOP"))
            .contains("* " + MESSAGES + " EXISTS")
            .contains("* FLAGS (")
            .contains("OK NOOP completed.");
        assertThat(otherClient.sendCommand("NOOP"))
            .doesNotContain("FLAGS")
            .contains("OK NOOP completed.");
    }

    private void appendMessageWithUserFlags(int count) throws Exception {
        Flags flags = new Flags();
        REGISTERED_KEYWORDS.forEach(flags::add);
        IntStream.range(0, count - REGISTERED_KEYWORDS.size())
            .mapToObj(i -> String.format("keyword%03d", i))
            .forEach(flags::add);
        inbox.appendMessage(MessageManager.AppendCommand.builder()
            .withFlags(flags)
            .build(SMALL_MESSAGE), session);
    }

    private List<String> announcedFlags(String response, String prefix) {
        return response.lines()
            .filter(line -> line.startsWith(prefix))
            .findFirst()
            .map(line -> Splitter.on(' ').splitToList(line.substring(prefix.length(), line.indexOf(')'))))
            .orElseThrow();
    }

    private void assertLimitedFlags(String response) {
        assertThat(announcedFlags(response, "* FLAGS ("))
            .containsAll(REGISTERED_KEYWORDS)
            .contains("\\Seen")
            .doesNotContain("\\*")
            .filteredOn(flag -> !flag.startsWith("\\"))
            .hasSize(ApplicableFlagBuilder.DEFAULT_MAX_APPLICABLE_USER_FLAGS);
        assertThat(announcedFlags(response, "* OK [PERMANENTFLAGS ("))
            .containsAll(REGISTERED_KEYWORDS)
            .contains("\\*")
            .filteredOn(flag -> !flag.startsWith("\\"))
            .hasSize(ApplicableFlagBuilder.DEFAULT_MAX_APPLICABLE_USER_FLAGS);
    }

    @Test
    void selectShouldLimitTheAnnouncedUserFlagsAndStillAllowToCreateSome() throws Exception {
        appendMessageWithUserFlags(100);

        assertLimitedFlags(testIMAPClient.sendCommand("SELECT INBOX"));
    }

    @Test
    void storeReachingTheLimitShouldAnnounceTheUserFlagsUpToIt() throws Exception {
        appendMessageWithUserFlags(ApplicableFlagBuilder.DEFAULT_MAX_APPLICABLE_USER_FLAGS - 1);
        testIMAPClient.sendCommand("SELECT INBOX");

        String response = testIMAPClient.sendCommand("STORE 1 +FLAGS (new1 new2)");

        assertLimitedFlags(response);
        assertThat(announcedFlags(response, "* FLAGS ("))
            .contains("new1")
            .doesNotContain("new2");
    }

    @Test
    void readOnlyMailboxShouldNotAllowToCreateUserFlags() throws Exception {
        appendMessageWithUserFlags(100);

        assertThat(testIMAPClient.sendCommand("EXAMINE INBOX"))
            .contains("* OK [PERMANENTFLAGS ()]")
            .doesNotContain("\\*");
    }

    @Test
    void mailboxWithoutWriteRightShouldNotAllowToCreateUserFlags() throws Exception {
        appendMessageWithUserFlags(100);
        mailboxManager.applyRightsCommand(MailboxPath.inbox(USER),
            MailboxACL.command().forUser(USER2).rights(MailboxACL.Right.Lookup, MailboxACL.Right.Read, MailboxACL.Right.WriteSeenFlag).asAddition(), session);
        otherClient.disconnect();
        otherClient.connect("127.0.0.1", imapServer.getListenAddresses().getFirst().getPort()).login(USER2.asString(), USER_PASS);

        String response = otherClient.sendCommand("SELECT #user." + USER.getLocalPart() + ".INBOX");

        assertThat(response)
            .contains("SELECT completed.")
            .doesNotContain("\\*");
        assertThat(announcedFlags(response, "* OK [PERMANENTFLAGS (")).containsExactly("\\Seen");
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown", "keyword090"})
    void userFlagsThatAreNotAnnouncedShouldBeStoredFetchedAndSearched(String userFlag) throws Exception {
        appendMessageWithUserFlags(100);
        inbox.appendMessage(MessageManager.AppendCommand.builder().build(SMALL_MESSAGE), session);
        assertThat(announcedFlags(testIMAPClient.sendCommand("SELECT INBOX"), "* FLAGS (")).doesNotContain(userFlag);

        assertThat(testIMAPClient.sendCommand("STORE 2 +FLAGS (" + userFlag + ")"))
            .contains(userFlag)
            .contains("OK STORE completed.");

        testIMAPClient.sendCommand("CLOSE");
        testIMAPClient.sendCommand("SELECT INBOX");
        assertThat(testIMAPClient.sendCommand("FETCH 2 (FLAGS)")).contains(userFlag);
        assertThat(testIMAPClient.sendCommand("SEARCH 2 KEYWORD " + userFlag)).contains("* SEARCH 2\r\n");
        assertThat(testIMAPClient.sendCommand("SEARCH 2 UNKEYWORD " + userFlag)).doesNotContain("* SEARCH 2");
    }
}
