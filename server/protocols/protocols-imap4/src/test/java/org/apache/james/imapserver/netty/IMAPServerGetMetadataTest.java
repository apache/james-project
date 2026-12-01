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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.model.MailboxAnnotation;
import org.apache.james.mailbox.model.MailboxAnnotationKey;
import org.apache.james.mailbox.model.MailboxPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

class IMAPServerGetMetadataTest extends AbstractIMAPServerTest {
    IMAPServer imapServer;
    private SocketChannel clientConnection;

    @BeforeEach
    void beforeEach() throws Exception {
        imapServer = createImapServer("imapServer.xml");
        int port = imapServer.getListenAddresses().get(0).getPort();
        MailboxSession session = memoryIntegrationResources.getMailboxManager().createSystemSession(USER);
        memoryIntegrationResources.getMailboxManager().createMailbox(MailboxPath.inbox(USER), session);
        memoryIntegrationResources.getMailboxManager().updateAnnotations(MailboxPath.inbox(USER), session,
            ImmutableList.of(MailboxAnnotation.newInstance(new MailboxAnnotationKey("/private/comment"), "Équipe RH")));
        clientConnection = SocketChannel.open();
        clientConnection.connect(new InetSocketAddress(LOCALHOST_IP, port));
        readBytes(clientConnection);
    }

    @AfterEach
    void tearDown() throws Exception {
        clientConnection.close();
        imapServer.destroy();
    }

    @Test
    void getMetadataShouldKeepNonAsciiCharacters() throws Exception {
        clientConnection.write(ByteBuffer.wrap(String.format("a1 LOGIN %s %s\r\n", USER.asString(), USER_PASS).getBytes(StandardCharsets.UTF_8)));
        readStringUntil(clientConnection, s -> s.contains("a1 OK"));

        clientConnection.write(ByteBuffer.wrap("a2 GETMETADATA INBOX /private/comment\r\n".getBytes(StandardCharsets.UTF_8)));

        String response = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> readUtf8Until(clientConnection, "\r\na2 "));
        assertThat(response)
            .contains("* METADATA \"INBOX\" (/private/comment {10}\r\nÉquipe RH)\r\n")
            .doesNotContain("?quipe");
    }

    private String readUtf8Until(SocketChannel channel, String end) throws IOException {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        ByteBuffer buffer = ByteBuffer.allocate(1024);
        while (!received.toString(StandardCharsets.UTF_8).contains(end)) {
            buffer.clear();
            if (channel.read(buffer) < 0) {
                break;
            }
            received.write(buffer.array(), 0, buffer.position());
        }
        return received.toString(StandardCharsets.UTF_8);
    }
}
