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

import static org.apache.james.jmap.JMAPTestingConstants.LOCALHOST_IP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import jakarta.mail.Flags;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.protocols.lib.mock.ConfigLoader;
import org.apache.james.util.ClassLoaderUtils;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import reactor.core.publisher.Flux;

class IMAPServerCompactUponInactivityTest extends AbstractIMAPServerTest {
    // Above compactUponInactivityMinMessages, 3.000, of imapServerCompactUponInactivity.xml
    private static final int MESSAGE_COUNT = 6000;

    private IMAPServer imapServer;
    private MailboxSession mailboxSession;
    private MessageManager inbox;
    private SocketChannel clientConnection;

    @BeforeEach
    void beforeEach() throws Exception {
        imapServer = createImapServer("imapServerCompactUponInactivity.xml");
        int port = imapServer.getListenAddresses().get(0).getPort();
        mailboxSession = memoryIntegrationResources.getMailboxManager().createSystemSession(USER);
        memoryIntegrationResources.getMailboxManager()
            .createMailbox(MailboxPath.inbox(USER), mailboxSession);
        inbox = memoryIntegrationResources.getMailboxManager().getMailbox(MailboxPath.inbox(USER), mailboxSession);
        Flux.range(0, MESSAGE_COUNT)
            .concatMap(i -> inbox.appendMessageReactive(MessageManager.AppendCommand.builder().build(SMALL_MESSAGE), mailboxSession))
            .blockLast();

        clientConnection = SocketChannel.open();
        clientConnection.connect(new InetSocketAddress(LOCALHOST_IP, port));
        readBytes(clientConnection);
        send("a0 LOGIN " + USER.asString() + " " + USER_PASS);
        readStringUntil(clientConnection, s -> s.contains("a0 OK"));
        send("a1 SELECT INBOX");
        readStringUntil(clientConnection, s -> s.contains("a1 OK [READ-WRITE] SELECT completed."));
    }

    @AfterEach
    void tearDown() throws Exception {
        clientConnection.close();
        imapServer.destroy();
    }

    private void send(String command) throws Exception {
        clientConnection.write(ByteBuffer.wrap((command + "\r\n").getBytes(StandardCharsets.UTF_8)));
    }

    private void awaitCompaction() {
        // Observes that the selected mailbox got compacted, so that the following commands run on the compacted mapping
        Awaitility.await().atMost(Duration.ofSeconds(10))
            .untilAsserted(() -> assertThat(metricFactory.countFor(ImapMetrics.IMAP_COMPACTIONS_UPON_INACTIVITY)).isEqualTo(1));
    }

    private List<String> sendAndRead(String tag, String command) throws Exception {
        send(tag + " " + command);
        return readStringUntil(clientConnection, s -> s.contains(tag + " OK"));
    }

    @Test
    void uncompressedMessagesNotBelowTheMinimumShouldBeRejected() throws Exception {
        HierarchicalConfiguration<ImmutableNode> configuration = ConfigLoader.getConfig(
            ClassLoaderUtils.getSystemResourceAsSharedStream("imapServerCompactUponInactivity.xml"));
        configuration.setProperty("compactUponInactivityUncompressedMessages", "3000");

        assertThatThrownBy(() -> createImapServer(configuration))
            .isInstanceOf(ConfigurationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "0ms", "-1s", "invalid"})
    void invalidDelaysShouldBeRejected(String delay) throws Exception {
        HierarchicalConfiguration<ImmutableNode> configuration = ConfigLoader.getConfig(
            ClassLoaderUtils.getSystemResourceAsSharedStream("imapServerCompactUponInactivity.xml"));
        configuration.setProperty("compactUponInactivityDelay", delay);

        assertThatThrownBy(() -> createImapServer(configuration))
            .isInstanceOf(ConfigurationException.class);
    }

    @Test
    void fetchingOldAndRecentMessagesShouldReturnTheirSequenceNumbersOnceInactive() throws Exception {
        awaitCompaction();

        assertThat(String.join("", sendAndRead("a2", "UID FETCH " + (MESSAGE_COUNT - 1) + " (FLAGS)")))
            .contains("* " + (MESSAGE_COUNT - 1) + " FETCH (FLAGS (\\Recent) UID " + (MESSAGE_COUNT - 1) + ")");
        assertThat(String.join("", sendAndRead("a3", "UID FETCH 10 (FLAGS)")))
            .contains("* 10 FETCH (FLAGS (\\Recent) UID 10)");
        assertThat(String.join("", sendAndRead("a4", "FETCH 11 (UID)")))
            .contains("* 11 FETCH (UID 11)");
    }

    @Test
    void idleShouldNotifyChangesOfOldAndNewMessagesOnceCompacted() throws Exception {
        send("a2 IDLE");
        readStringUntil(clientConnection, s -> s.contains("+ Idling"));
        awaitCompaction();

        inbox.appendMessage(MessageManager.AppendCommand.builder().build(SMALL_MESSAGE), mailboxSession);
        assertThat(String.join("", readStringUntil(clientConnection, s -> s.contains("EXISTS"))))
            .contains("* " + (MESSAGE_COUNT + 1) + " EXISTS");

        inbox.setFlags(new Flags(Flags.Flag.DELETED), MessageManager.FlagsUpdateMode.ADD, MessageRange.one(MessageUid.of(10)), mailboxSession);
        inbox.expunge(MessageRange.one(MessageUid.of(10)), mailboxSession);
        assertThat(String.join("", readStringUntil(clientConnection, s -> s.contains("EXPUNGE"))))
            .contains("* 10 EXPUNGE");

        send("DONE");
        readStringUntil(clientConnection, s -> s.contains("a2 OK IDLE completed."));
        assertThat(String.join("", sendAndRead("a3", "UID FETCH " + (MESSAGE_COUNT + 1) + " (UID)")))
            .contains("* " + MESSAGE_COUNT + " FETCH (UID " + (MESSAGE_COUNT + 1) + ")");
    }

    @Test
    void expungingARecentMessageShouldShiftTheFollowingOnesOnceCompacted() throws Exception {
        awaitCompaction();

        sendAndRead("a2", "UID STORE " + (MESSAGE_COUNT - 10) + " +FLAGS (\\Deleted)");
        assertThat(String.join("", sendAndRead("a3", "EXPUNGE")))
            .contains("* " + (MESSAGE_COUNT - 10) + " EXPUNGE");

        assertThat(String.join("", sendAndRead("a4", "UID FETCH " + MESSAGE_COUNT + " (UID)")))
            .contains("* " + (MESSAGE_COUNT - 1) + " FETCH (UID " + MESSAGE_COUNT + ")");
        assertThat(String.join("", sendAndRead("a5", "UID FETCH 1 (UID)")))
            .contains("* 1 FETCH (UID 1)");
    }
}
