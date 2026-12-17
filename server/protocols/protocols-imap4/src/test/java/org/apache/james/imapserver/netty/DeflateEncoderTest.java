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

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import org.apache.james.imap.message.Literal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.stream.ChunkedWriteHandler;

class DeflateEncoderTest {
    static class TrackingDeflater extends Deflater {
        final AtomicBoolean ended = new AtomicBoolean(false);

        TrackingDeflater() {
            super(5, true);
        }

        @Override
        public void end() {
            ended.set(true);
            super.end();
        }
    }

    @Test
    void eachWriteShouldBeDecodableOnItsOwn() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(5));
        Inflater inflater = new Inflater(true);

        assertThat(writeAndInflate(channel, inflater, "* 1 FETCH (FLAGS (\\Seen))\r\n".getBytes(StandardCharsets.US_ASCII)))
            .isEqualTo("* 1 FETCH (FLAGS (\\Seen))\r\n");
        assertThat(writeAndInflate(channel, inflater, "A1 OK FETCH completed.\r\n".getBytes(StandardCharsets.US_ASCII)))
            .isEqualTo("A1 OK FETCH completed.\r\n");

        inflater.end();
        channel.finishAndReleaseAll();
    }

    @Test
    void incompressibleWritesLargerThanTheOutputEstimateShouldBeEncodedEntirely() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(5));
        Inflater inflater = new Inflater(true);
        byte[] random = new byte[1024 * 1024];
        new Random(42).nextBytes(random);

        assertThat(writeAndInflate(channel, inflater, random))
            .isEqualTo(new String(random, StandardCharsets.ISO_8859_1));

        inflater.end();
        channel.finishAndReleaseAll();
    }

    @Test
    void closingTheConnectionShouldReleaseTheDeflater() {
        TrackingDeflater deflater = new TrackingDeflater();
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(deflater));
        channel.writeOutbound(Unpooled.copiedBuffer("* OK\r\n", StandardCharsets.US_ASCII));

        channel.finishAndReleaseAll();

        assertThat(deflater.ended).isTrue();
    }

    @Test
    void fileBackedLiteralsShouldGoThroughTheCompressor(@TempDir Path tempDir) throws Exception {
        // Zero-copy would bypass the compressor: the client would get the file in clear in the compressed stream
        EmbeddedChannel channel = new EmbeddedChannel(new DeflateEncoder(5), new ChunkedWriteHandler());
        ChannelImapResponseWriter writer = new ChannelImapResponseWriter(channel, true);
        byte[] content = new byte[64 * 1024];
        new Random(42).nextBytes(content);
        Path file = Files.write(tempDir.resolve("literal"), content);
        Inflater inflater = new Inflater(true);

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

        assertThat(inflate(channel, inflater))
            .isEqualTo(new String(content, StandardCharsets.ISO_8859_1));

        inflater.end();
        channel.finishAndReleaseAll();
    }

    private String writeAndInflate(EmbeddedChannel channel, Inflater inflater, byte[] data) throws DataFormatException {
        channel.writeOutbound(Unpooled.wrappedBuffer(data));
        return inflate(channel, inflater);
    }

    private String inflate(EmbeddedChannel channel, Inflater inflater) throws DataFormatException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        Object message;
        while ((message = channel.readOutbound()) != null) {
            assertThat(message).isInstanceOf(ByteBuf.class);
            ByteBuf out = (ByteBuf) message;
            byte[] bytes = new byte[out.readableBytes()];
            out.readBytes(bytes);
            compressed.write(bytes, 0, bytes.length);
            out.release();
        }

        inflater.setInput(compressed.toByteArray());
        ByteArrayOutputStream inflated = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = inflater.inflate(buffer)) > 0) {
            inflated.write(buffer, 0, read);
        }
        return inflated.toString(StandardCharsets.ISO_8859_1);
    }
}
