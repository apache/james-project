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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import org.apache.james.imap.message.Literal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.stream.ChunkedStream;
import io.netty.handler.stream.ChunkedWriteHandler;

class DeflateEncoderTest {
    private static final byte[] FETCH = "* 1 FETCH (UID 42 FLAGS (\\Seen) ENVELOPE (\"Thu, 17 Dec 2026 10:00:00 +0100\" \"Weekly meeting notes\"))\r\n"
        .getBytes(StandardCharsets.US_ASCII);

    private DeflaterPool pool;
    private Inflater inflater;

    @BeforeEach
    void setUp() {
        // Embedded channels run on the test thread: they share the compressors of that thread, as the connections
        // of an event loop do
        pool = new DeflaterPool(5, 2);
        inflater = new Inflater(true);
    }

    @AfterEach
    void tearDown() {
        inflater.end();
    }

    @Test
    void eachWriteShouldBeDecodableOnItsOwn() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(pool));

        assertThat(inflate(inflater, writeAndRead(channel, "* 1 FETCH (FLAGS (\\Seen))\r\n".getBytes(StandardCharsets.US_ASCII))))
            .isEqualTo("* 1 FETCH (FLAGS (\\Seen))\r\n");
        // Outside of a response, the compressor is given back at each flush: a decompressor that never saw the first
        // write decodes the second one
        Inflater freshInflater = new Inflater(true);
        try {
            assertThat(inflate(freshInflater, writeAndRead(channel, "A1 OK FETCH completed.\r\n".getBytes(StandardCharsets.US_ASCII))))
                .isEqualTo("A1 OK FETCH completed.\r\n");
        } finally {
            freshInflater.end();
        }

        channel.finishAndReleaseAll();
    }

    @Test
    void incompressibleWritesLargerThanTheOutputEstimateShouldBeEncodedEntirely() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(pool));
        byte[] random = new byte[1024 * 1024];
        new Random(42).nextBytes(random);

        assertThat(inflate(inflater, writeAndRead(channel, random)))
            .isEqualTo(new String(random, StandardCharsets.ISO_8859_1));

        channel.finishAndReleaseAll();
    }

    @Test
    void compressorShouldBeGivenBackAtFlushOutsideOfAResponse() {
        DeflateEncoder encoder = new DeflateEncoder(pool);
        EmbeddedChannel channel = new EmbeddedChannel(encoder);

        writeAndRead(channel, FETCH);

        assertThat(encoder.holdsCompressor()).isFalse();
        assertThat(pool.idleCount()).isEqualTo(1);
        channel.finishAndReleaseAll();
    }

    @Test
    void compressorShouldBeKeptAcrossTheFlushesOfAResponse() {
        DeflateEncoder encoder = new DeflateEncoder(pool);
        EmbeddedChannel channel = new EmbeddedChannel(encoder);
        DeflateEncoder.startResponse(channel);

        writeAndRead(channel, FETCH);
        writeAndRead(channel, FETCH);

        assertThat(encoder.holdsCompressor()).isTrue();
        assertThat(pool.idleCount()).isZero();
        channel.finishAndReleaseAll();
    }

    @Test
    void endingTheResponseShouldGiveTheCompressorBack() {
        DeflateEncoder encoder = new DeflateEncoder(pool);
        EmbeddedChannel channel = new EmbeddedChannel(encoder);
        DeflateEncoder.startResponse(channel);
        writeAndRead(channel, FETCH);

        DeflateEncoder.endResponse(channel);

        assertThat(encoder.holdsCompressor()).isFalse();
        assertThat(pool.idleCount()).isEqualTo(1);
        channel.finishAndReleaseAll();
    }

    @Test
    void closingTheConnectionDuringAResponseShouldGiveTheCompressorBack() {
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(pool));
        DeflateEncoder.startResponse(channel);
        writeAndRead(channel, FETCH);

        channel.finishAndReleaseAll();

        assertThat(pool.idleCount()).isEqualTo(1);
    }

    @Test
    void poolShouldKeepABoundedNumberOfIdleCompressors() {
        EmbeddedChannel channel1 = new EmbeddedChannel(new DeflateEncoder(pool));
        EmbeddedChannel channel2 = new EmbeddedChannel(new DeflateEncoder(pool));
        EmbeddedChannel channel3 = new EmbeddedChannel(new DeflateEncoder(pool));
        for (EmbeddedChannel channel : new EmbeddedChannel[] {channel1, channel2, channel3}) {
            DeflateEncoder.startResponse(channel);
            writeAndRead(channel, FETCH);
        }

        for (EmbeddedChannel channel : new EmbeddedChannel[] {channel1, channel2, channel3}) {
            DeflateEncoder.endResponse(channel);
        }

        assertThat(pool.idleCount()).isEqualTo(2);
        channel1.finishAndReleaseAll();
        channel2.finishAndReleaseAll();
        channel3.finishAndReleaseAll();
    }

    @Test
    void interleavedResponsesOfConnectionsSharingAThreadShouldBeDecodable() throws Exception {
        EmbeddedChannel alice = new EmbeddedChannel(new DeflateEncoder(pool));
        EmbeddedChannel bob = new EmbeddedChannel(new DeflateEncoder(pool));
        Inflater bobInflater = new Inflater(true);
        DeflateEncoder.startResponse(alice);
        DeflateEncoder.startResponse(bob);

        for (int i = 0; i < 20; i++) {
            String toAlice = "* " + i + " FETCH (UID " + i + " BODY[] {5}\r\nalice)\r\n";
            String toBob = "* " + i + " FETCH (UID " + i + " BODY[] {3}\r\nbob)\r\n";
            assertThat(inflate(inflater, writeAndRead(alice, toAlice.getBytes(StandardCharsets.US_ASCII)))).isEqualTo(toAlice);
            assertThat(inflate(bobInflater, writeAndRead(bob, toBob.getBytes(StandardCharsets.US_ASCII)))).isEqualTo(toBob);
            if (i % 5 == 4) {
                // Both compressors go back to the pool, which hands the last given back first: alice, writing first,
                // goes on with the compressor bob used, and bob with the one of alice
                DeflateEncoder.endResponse(alice);
                DeflateEncoder.endResponse(bob);
                DeflateEncoder.startResponse(alice);
                DeflateEncoder.startResponse(bob);
            }
        }

        bobInflater.end();
        alice.finishAndReleaseAll();
        bob.finishAndReleaseAll();
    }

    @Test
    void writesOfAResponseShouldBeCompressedAgainstEachOther() {
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(pool));
        DeflateEncoder.startResponse(channel);

        byte[] first = writeAndRead(channel, FETCH);
        byte[] second = writeAndRead(channel, FETCH);

        assertThat(second.length).isLessThan(first.length / 2);
        channel.finishAndReleaseAll();
    }

    @Test
    void responsesShouldNotReferenceThePreviousOnes() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(pool));
        DeflateEncoder.startResponse(channel);
        byte[] first = writeAndRead(channel, FETCH);
        DeflateEncoder.endResponse(channel);

        DeflateEncoder.startResponse(channel);
        byte[] second = writeAndRead(channel, FETCH);

        assertThat(second).isEqualTo(first);
        // A decompressor that never saw the first response decodes the second one: it references no earlier data
        Inflater freshInflater = new Inflater(true);
        try {
            assertThat(inflate(freshInflater, second)).isEqualTo(new String(FETCH, StandardCharsets.US_ASCII));
        } finally {
            freshInflater.end();
        }
        channel.finishAndReleaseAll();
    }

    @Test
    void responseBoundariesShouldApplyAfterTheWritesQueuedBeforeThem() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(pool), new ChunkedWriteHandler());
        // The literal repeats the next response: compressed against it, that response would be a back reference
        byte[] literal = new String(FETCH, StandardCharsets.US_ASCII).repeat(1000).getBytes(StandardCharsets.US_ASCII);

        // A slow client: the chunks of the literal wait in front of the encoder until the channel is writable again
        channel.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
        DeflateEncoder.startResponse(channel);
        channel.writeAndFlush(new ChunkedStream(new ByteArrayInputStream(literal)));
        DeflateEncoder.endResponse(channel);
        // The next command already writes its response when the literal gets written
        DeflateEncoder.startResponse(channel);
        channel.writeAndFlush(Unpooled.wrappedBuffer(FETCH));
        channel.unsafe().outboundBuffer().setUserDefinedWritability(1, true);
        channel.runPendingTasks();
        DeflateEncoder.endResponse(channel);

        List<byte[]> writes = readCompressedWrites(channel);
        byte[] lastResponse = writes.removeLast();
        // A decompressor that never saw the literal decodes the next response: it references no part of the literal
        Inflater freshInflater = new Inflater(true);
        try {
            assertThat(inflate(freshInflater, lastResponse)).isEqualTo(new String(FETCH, StandardCharsets.US_ASCII));
        } finally {
            freshInflater.end();
        }
        ByteArrayOutputStream literalWrites = new ByteArrayOutputStream();
        writes.forEach(literalWrites::writeBytes);
        assertThat(inflate(inflater, literalWrites.toByteArray())).isEqualTo(new String(literal, StandardCharsets.US_ASCII));
        channel.finishAndReleaseAll();
    }

    @Test
    void fileBackedLiteralsShouldGoThroughTheCompressor(@TempDir Path tempDir) throws Exception {
        // Zero-copy would bypass the compressor: the client would get the file in clear in the compressed stream
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(pool), new ChunkedWriteHandler());
        ChannelImapResponseWriter writer = new ChannelImapResponseWriter(channel, true);
        byte[] content = new byte[64 * 1024];
        new Random(42).nextBytes(content);
        Path file = Files.write(tempDir.resolve("literal"), content);

        writer.write(new Literal() {
            @Override
            public long size() {
                return content.length;
            }

            @Override
            public InputStream getInputStream() throws IOException {
                return new FileInputStream(file.toFile());
            }
        });
        channel.runPendingTasks();

        assertThat(inflate(inflater, readCompressed(channel)))
            .isEqualTo(new String(content, StandardCharsets.ISO_8859_1));

        channel.finishAndReleaseAll();
    }

    private byte[] writeAndRead(EmbeddedChannel channel, byte[] data) {
        channel.writeOutbound(Unpooled.wrappedBuffer(data));
        return readCompressed(channel);
    }

    private byte[] readCompressed(EmbeddedChannel channel) {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        readCompressedWrites(channel).forEach(compressed::writeBytes);
        return compressed.toByteArray();
    }

    private List<byte[]> readCompressedWrites(EmbeddedChannel channel) {
        List<byte[]> writes = new ArrayList<>();
        Object message;
        while ((message = channel.readOutbound()) != null) {
            assertThat(message).isInstanceOf(ByteBuf.class);
            ByteBuf out = (ByteBuf) message;
            byte[] bytes = new byte[out.readableBytes()];
            out.readBytes(bytes);
            writes.add(bytes);
            out.release();
        }
        return writes;
    }

    private String inflate(Inflater inflater, byte[] compressed) throws DataFormatException {
        inflater.setInput(compressed);
        ByteArrayOutputStream inflated = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = inflater.inflate(buffer)) > 0) {
            inflated.write(buffer, 0, read);
        }
        return inflated.toString(StandardCharsets.ISO_8859_1);
    }
}
