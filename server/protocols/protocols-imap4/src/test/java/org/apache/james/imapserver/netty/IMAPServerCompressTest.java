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

import static jakarta.mail.Folder.READ_WRITE;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import jakarta.mail.FetchProfile;
import jakarta.mail.Session;
import jakarta.mail.Store;

import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.inmemory.InMemoryMailboxManager;
import org.apache.james.mailbox.model.MailboxPath;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.compression.JdkZlibDecoder;
import io.netty.handler.codec.compression.ZlibWrapper;


@SuppressWarnings("checkstyle:membername")
class IMAPServerCompressTest extends AbstractIMAPServerTest {
    IMAPServer imapServer;
    private int port;

    @BeforeEach
    void beforeEach() throws Exception {
        imapServer = createImapServer("imapServerCompress.xml");
        port = imapServer.getListenAddresses().get(0).getPort();
    }

    @AfterEach
    void tearDown() {
        imapServer.destroy();
    }

    @Test
    void shouldNotThrowWhenCompressionEnabled() throws Exception {
        InMemoryMailboxManager mailboxManager = memoryIntegrationResources.getMailboxManager();
        MailboxSession mailboxSession = mailboxManager.createSystemSession(USER);
        mailboxManager.createMailbox(
            MailboxPath.inbox(USER),
            mailboxSession);
        mailboxManager.getMailbox(MailboxPath.inbox(USER), mailboxSession)
            .appendMessage(MessageManager.AppendCommand.builder().build("header: value\r\n\r\nbody"), mailboxSession);

        Properties props = new Properties();
        props.put("mail.imap.user", USER.asString());
        props.put("mail.imap.host", "127.0.0.1");
        props.put("mail.imap.auth.mechanisms", "LOGIN");
        props.put("mail.imap.compress.enable", true);
        final Session session = Session.getInstance(props);
        final Store store = session.getStore("imap");
        store.connect("127.0.0.1", port, USER.asString(), USER_PASS);
        final FetchProfile fetchProfile = new FetchProfile();
        fetchProfile.add(FetchProfile.Item.ENVELOPE);
        final IMAPFolder inbox = (IMAPFolder) store.getFolder("INBOX");
        inbox.open(READ_WRITE);

        inbox.getMessageByUID(1);
    }

    @Test
    void compressShouldFailWhenUnknownCompressionAlgorithm() throws Exception {
        String reply = testIMAPClient.connect("127.0.0.1", port)
            .login(USER.asString(), USER_PASS)
            .sendCommand("COMPRESS BAD");

        assertThat(reply).contains("AAAB BAD COMPRESS failed. Illegal arguments.");
    }

    @Test
    void compressShouldBeRejectedBeforeAuthentication() throws Exception {
        String reply = testIMAPClient.connect("127.0.0.1", port)
            .sendCommand("COMPRESS DEFLATE");

        assertThat(reply).contains("AAAA NO COMPRESS failed. Command not valid in this state.");
    }

    @Test
    void commandsPipelinedAfterCompressShouldNotBeRunAsPlainText() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            OutputStream out = socket.getOutputStream();
            in.readLine();
            out.write(("a LOGIN " + USER.asString() + " " + USER_PASS + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(in.readLine()).startsWith("a OK");

            out.write("c0 COMPRESS DEFLATE\r\ni0 NOOP\r\ni1 CAPABILITY\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();

            List<String> lines = new ArrayList<>();
            String line;
            while ((line = in.readLine()) != null) {
                lines.add(line);
            }
            assertThat(lines).noneMatch(l -> l.startsWith("i0 ") || l.startsWith("i1 ") || l.startsWith("* CAPABILITY"));
        }
    }

    @Test
    void loginPipelinedAfterACompressBeforeAuthenticationShouldBeProcessed() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            OutputStream out = socket.getOutputStream();
            in.readLine();

            out.write(("a COMPRESS DEFLATE\r\nb LOGIN " + USER.asString() + " " + USER_PASS + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();

            assertThat(in.readLine()).startsWith("a NO");
            assertThat(in.readLine()).startsWith("b OK");
        }
    }

    @Test
    void commandsPipelinedAfterACompressWithAnUnknownAlgorithmShouldBeProcessed() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            OutputStream out = socket.getOutputStream();
            in.readLine();
            out.write(("a LOGIN " + USER.asString() + " " + USER_PASS + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(in.readLine()).startsWith("a OK");

            out.write("c0 COMPRESS FOO\r\ni0 NOOP\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();

            assertThat(in.readLine()).startsWith("c0 BAD");
            assertThat(in.readLine()).startsWith("i0 OK");
        }
    }

    @Test
    void compressPipelinedBehindLoginShouldNotStartCompression() throws Exception {
        // Decoded before the authentication, what follows it is not held back: compression would run it as commands
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            OutputStream out = socket.getOutputStream();
            in.readLine();

            out.write(("a LOGIN " + USER.asString() + " " + USER_PASS + "\r\nc0 COMPRESS DEFLATE\r\ni0 NOOP\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            out.flush();

            assertThat(in.readLine()).startsWith("a OK");
            assertThat(in.readLine()).startsWith("c0 NO");
            assertThat(in.readLine()).startsWith("i0 OK");

            // The session goes on uncompressed
            out.write("i1 NOOP\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(in.readLine()).startsWith("i1 OK");
        }
    }

    @Test
    void compressPipelinedBehindLoginAndEnableShouldNotStartCompression() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            OutputStream out = socket.getOutputStream();
            in.readLine();

            out.write(("a LOGIN " + USER.asString() + " " + USER_PASS + "\r\ne0 ENABLE UTF8=ACCEPT\r\nc0 COMPRESS DEFLATE\r\ni0 NOOP\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            out.flush();

            assertThat(in.readLine()).startsWith("a OK");
            assertThat(in.readLine()).startsWith("* ENABLED");
            assertThat(in.readLine()).startsWith("e0 OK");
            assertThat(in.readLine()).startsWith("c0 NO");
            assertThat(in.readLine()).startsWith("i0 OK");

            // The session goes on uncompressed
            out.write("i1 NOOP\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(in.readLine()).startsWith("i1 OK");
        }
    }

    @Test
    void commandsFollowingARefusedCompressShouldBeProcessed() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            OutputStream out = socket.getOutputStream();
            in.readLine();

            out.write("c0 COMPRESS DEFLATE\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(in.readLine()).startsWith("c0 NO");

            out.write("i0 NOOP\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(in.readLine()).startsWith("i0 OK");
        }
    }

    @Test
    void responsesOfSuccessiveCommandsShouldNotReferenceEachOther() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            readClearLine(in);
            out.write(("a LOGIN " + USER.asString() + " " + USER_PASS + "\r\n").getBytes(StandardCharsets.US_ASCII));
            assertThat(readClearLine(in)).startsWith("a OK");
            out.write("c COMPRESS DEFLATE\r\n".getBytes(StandardCharsets.US_ASCII));
            assertThat(readClearLine(in)).startsWith("c OK");

            Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
            Inflater inflater = new Inflater(true);
            Inflater freshInflater = new Inflater(true);
            try {
                compressedResponse(in, out, deflater, inflater, "n1");
                byte[] second = compressedResponse(in, out, deflater, inflater, "n2");

                // A decompressor that never saw the first response decodes the second one
                freshInflater.setInput(second);
                byte[] inflated = new byte[1024];
                int length = freshInflater.inflate(inflated);
                assertThat(new String(inflated, 0, length, StandardCharsets.US_ASCII)).startsWith("n2 OK NOOP");
            } finally {
                deflater.end();
                inflater.end();
                freshInflater.end();
            }
        }
    }

    private static byte[] compressedResponse(InputStream in, OutputStream out, Deflater deflater, Inflater inflater, String tag) throws Exception {
        deflater.setInput((tag + " NOOP\r\n").getBytes(StandardCharsets.US_ASCII));
        byte[] command = new byte[1024];
        out.write(command, 0, deflater.deflate(command, 0, command.length, Deflater.SYNC_FLUSH));
        out.flush();

        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        StringBuilder response = new StringBuilder();
        byte[] buffer = new byte[1024];
        byte[] inflated = new byte[4096];
        while (!response.toString().matches("(?s)(.*\r\n)?" + tag + " OK[^\r]*\r\n")) {
            int read = in.read(buffer);
            assertThat(read).isPositive();
            compressed.write(buffer, 0, read);
            inflater.setInput(buffer, 0, read);
            int length;
            while ((length = inflater.inflate(inflated)) > 0) {
                response.append(new String(inflated, 0, length, StandardCharsets.US_ASCII));
            }
        }
        return compressed.toByteArray();
    }

    private static String readClearLine(InputStream in) throws Exception {
        // Byte by byte: nothing following the line, possibly compressed, is consumed
        StringBuilder line = new StringBuilder();
        int read;
        while ((read = in.read()) != -1 && read != '\n') {
            line.append((char) read);
        }
        return line.toString();
    }

    @Test
    void compressDeflateShouldInflateLargeReadsInBoundedChunks() {
        // As NettyImapSession#startCompression builds it
        EmbeddedChannel channel = new EmbeddedChannel(new JdkZlibDecoder(ZlibWrapper.NONE));
        byte[] plain = new byte[1024 * 1024];
        Arrays.fill(plain, (byte) ' ');
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION, true);
        deflater.setInput(plain);
        byte[] compressed = new byte[8192];
        int length = deflater.deflate(compressed, 0, compressed.length, Deflater.SYNC_FLUSH);
        deflater.end();

        channel.writeInbound(Unpooled.wrappedBuffer(compressed, 0, length));

        long total = 0;
        ByteBuf chunk;
        while ((chunk = channel.readInbound()) != null) {
            try {
                assertThat(chunk.readableBytes()).isLessThanOrEqualTo(64 * 1024);
                total += chunk.readableBytes();
            } finally {
                chunk.release();
            }
        }
        assertThat(total).isEqualTo(plain.length);
        channel.finishAndReleaseAll();
    }
}
