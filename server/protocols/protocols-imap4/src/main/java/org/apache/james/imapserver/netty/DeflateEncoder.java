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

import java.nio.ByteBuffer;
import java.util.zip.Deflater;

import com.google.common.annotations.VisibleForTesting;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;

/**
 * Raw DEFLATE encoder for IMAP COMPRESS (RFC 4978): every write is compressed and sync-flushed, so the client
 * can decode it without waiting for more data.
 *
 * Unlike Netty's JdkZlibEncoder, the native memory of the {@link Deflater} (about 256 KiB) is released as soon
 * as the handler leaves the pipeline, including when the client closes the connection: JdkZlibEncoder only ends
 * it when the channel is closed through the pipeline, leaving it to the garbage collector otherwise.
 */
public class DeflateEncoder extends MessageToByteEncoder<ByteBuf> {
    private static final int MIN_OUTPUT_CHUNK = 64;

    private final Deflater deflater;

    public DeflateEncoder(int compressionLevel) {
        this(new Deflater(compressionLevel, true));
    }

    @VisibleForTesting
    DeflateEncoder(Deflater deflater) {
        super(ByteBuf.class, false);
        this.deflater = deflater;
    }

    @Override
    protected ByteBuf allocateBuffer(ChannelHandlerContext ctx, ByteBuf msg, boolean preferDirect) {
        // Incompressible data grows by a few bytes per stored block, plus the sync flush marker
        int estimate = msg.readableBytes() + (msg.readableBytes() >> 12) * 5 + 16;
        return ctx.alloc().heapBuffer(estimate);
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, ByteBuf in, ByteBuf out) {
        if (!in.isReadable()) {
            return;
        }
        deflater.setInput(in.nioBuffer());
        in.skipBytes(in.readableBytes());

        // A sync flush consumes all the input: keep deflating while the output buffer gets filled up
        boolean outputFull;
        do {
            out.ensureWritable(MIN_OUTPUT_CHUNK);
            int writable = out.writableBytes();
            ByteBuffer target = out.nioBuffer(out.writerIndex(), writable);
            int written = deflater.deflate(target, Deflater.SYNC_FLUSH);
            out.writerIndex(out.writerIndex() + written);
            outputFull = written == writable;
        } while (outputFull || !deflater.needsInput());
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        super.handlerRemoved(ctx);
        deflater.end();
    }
}
