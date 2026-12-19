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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.protocols.lib.mock.ConfigLoader;
import org.apache.james.util.ClassLoaderUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IMAPServerFetchPartsTest extends AbstractIMAPServerTest {
    private static final String NESTED_MESSAGE = """
        Subject: outer
        MIME-Version: 1.0
        Content-Type: multipart/mixed; boundary=b

        --b
        Content-Type: message/rfc822

        Subject: inner
        Content-Type: text/plain

        inner body
        --b
        Content-Type: text/plain
        Content-Language: en

        second
        --b--
        """.replace("\n", "\r\n");

    private IMAPServer imapServer;
    private Socket socket;
    private BufferedReader reader;

    @BeforeEach
    void beforeEach() throws Exception {
        start(imapConfiguration());
    }

    @AfterEach
    void tearDown() throws Exception {
        stop();
    }

    private void start(HierarchicalConfiguration<ImmutableNode> configuration) throws Exception {
        imapServer = createImapServer(configuration);
        int port = imapServer.getListenAddresses().getFirst().getPort();
        testIMAPClient.connect("127.0.0.1", port)
            .login(USER.asString(), USER_PASS)
            .append("INBOX", NESTED_MESSAGE);

        socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(30_000);
        reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        reader.readLine();
        send("LOGIN " + USER.asString() + " " + USER_PASS);
        send("SELECT INBOX");
    }

    private void stop() throws Exception {
        socket.close();
        imapServer.destroy();
    }

    // The IMAP client of commons-net does not read responses having several literals
    private String send(String command) throws Exception {
        socket.getOutputStream().write(("A1 " + command + "\r\n").getBytes(StandardCharsets.US_ASCII));
        StringBuilder response = new StringBuilder();
        String line;
        do {
            line = reader.readLine();
            response.append(line).append("\r\n");
        } while (line != null && !line.startsWith("A1 "));
        return response.toString();
    }

    private HierarchicalConfiguration<ImmutableNode> imapConfiguration() throws Exception {
        return ConfigLoader.getConfig(ClassLoaderUtils.getSystemResourceAsSharedStream("imapServer.xml"));
    }

    @Test
    void fetchShouldReturnBothContentAndMimeHeadersOfAPart() throws Exception {
        assertThat(send("FETCH 1 (BODY.PEEK[2] BODY.PEEK[2.MIME])"))
            .contains("* 1 FETCH (BODY[2] {6}\r\nsecond BODY[2.MIME] {50}\r\nContent-Type: text/plain\r\nContent-Language: en\r\n\r\n)\r\n")
            .contains("OK FETCH completed.");
    }

    @Test
    void fetchShouldReturnNoMimeHeadersForTheSinglePartOfANestedMessage() throws Exception {
        assertThat(send("FETCH 1 (BODY.PEEK[1.1] BODY.PEEK[1.1.MIME])"))
            .contains("* 1 FETCH (BODY[1.1] {10}\r\ninner body BODY[1.1.MIME] {0}\r\n)\r\n")
            .contains("OK FETCH completed.");
    }

    @Test
    void fetchShouldReturnNoMimeHeadersForTheSinglePartOfALastNestedMessage() throws Exception {
        String secondPart = "Content-Type: text/plain\r\nContent-Language: en\r\n\r\nsecond\r\n--b";
        testIMAPClient.append("INBOX", NESTED_MESSAGE.replace("--b\r\n" + secondPart, "--b"));
        send("SELECT INBOX");

        assertThat(send("FETCH 2 (BODY.PEEK[1.1] BODY.PEEK[1.1.MIME])"))
            .contains("* 2 FETCH (BODY[1.1] {10}\r\ninner body BODY[1.1.MIME] {0}\r\n)\r\n")
            .contains("OK FETCH completed.");
    }

    @Test
    void fetchShouldReturnNoHeaderNorTextForAPartThatIsNotAMessage() throws Exception {
        String textPart = "--b\r\nContent-Type: text/plain\r\n\r\nfirst\r\n";
        testIMAPClient.append("INBOX", NESTED_MESSAGE.replaceFirst("--b\r\n", textPart + "--b\r\n"));
        send("SELECT INBOX");

        assertThat(send("FETCH 2 (BODY.PEEK[1] BODY.PEEK[1.HEADER] BODY.PEEK[1.TEXT] BODY.PEEK[2.TEXT])"))
            .contains("* 2 FETCH (BODY[1] {5}\r\nfirst BODY[1.HEADER] {2}\r\n\r\n BODY[1.TEXT] {0}\r\n BODY[2.TEXT] {10}\r\ninner body)\r\n")
            .contains("OK FETCH completed.");
    }

    @Test
    void fetchShouldReturnBothHeaderAndTextOfANestedMessage() throws Exception {
        assertThat(send("FETCH 1 (BODY.PEEK[1.HEADER] BODY.PEEK[1.TEXT])"))
            .contains("* 1 FETCH (BODY[1.HEADER] {44}\r\nSubject: inner\r\nContent-Type: text/plain\r\n\r\n BODY[1.TEXT] {10}\r\ninner body)\r\n")
            .contains("OK FETCH completed.");
    }
}
