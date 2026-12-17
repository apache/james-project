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
import java.util.function.Consumer;
import java.util.zip.Deflater;

import com.google.common.annotations.VisibleForTesting;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.MessageToByteEncoder;

/**
 * Raw DEFLATE encoder for IMAP COMPRESS (RFC 4978): every write is compressed and sync-flushed, so the client
 * can decode it without waiting for more data.
 *
 * The compressor is leased from a {@link DeflaterPool} shared by the connections of the event loop, rather than owned
 * by the connection: a connection idling (IDLE, between commands) holds no compression memory. The lease spans a
 * response, so that its parts compress against each other:
 *
 *  - {@link #startResponse(Channel)} keeps the compressor across the flushes of a command,
 *  - {@link #endResponse(Channel)}, once the tagged response is written, gives it back,
 *  - outside of a response (untagged responses during IDLE, BYE...) it is given back at each flush.
 *
 * Giving it back resets its dictionary: as Dovecot does, no response can reference the content of a previous one,
 * which prevents CRIME-like attacks correlating the compressed size of a response with attacker controlled content
 * of another response (eg a delivered mail).
 *
 * Only used on the event loop of the connection, which is the only one encoding its writes.
 */
public class DeflateEncoder extends MessageToByteEncoder<ByteBuf> {
    private static final int MIN_OUTPUT_CHUNK = 64;

    private static final Object START_OF_RESPONSE = new Object();
    private static final Object END_OF_RESPONSE = new Object();

    /**
     * Keep the compressor of the connection until {@link #endResponse(Channel)}: called when a command starts.
     */
    public static void startResponse(Channel channel) {
        // Applied at the next flush, which writes the first response of the command
        signal(channel, START_OF_RESPONSE, channel::write);
    }

    /**
     * Give the compressor of the connection back: called once the tagged response of a command is written, or once
     * the command waits for the client (IDLE...).
     */
    public static void endResponse(Channel channel) {
        signal(channel, END_OF_RESPONSE, channel::writeAndFlush);
    }

    private static void signal(Channel channel, Object marker, Consumer<Object> write) {
        if (channel.pipeline().get(DeflateEncoder.class) != null) {
            // Written through the pipeline rather than applied to the encoder: the writes still queued in front of
            // the encoder (eg the chunks of a literal a slow client has not read yet) are encoded before the marker
            write.accept(marker);
        }
    }

    private final DeflaterPool pool;
    private Deflater leased;
    private boolean responseInProgress;

    public DeflateEncoder(DeflaterPool pool) {
        super(ByteBuf.class, false);
        this.pool = pool;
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
        if (leased == null) {
            leased = pool.lease();
        }
        leased.setInput(in.nioBuffer());
        in.skipBytes(in.readableBytes());

        // A sync flush consumes all the input: keep deflating while the output buffer gets filled up
        boolean outputFull;
        do {
            out.ensureWritable(MIN_OUTPUT_CHUNK);
            int writable = out.writableBytes();
            ByteBuffer target = out.nioBuffer(out.writerIndex(), writable);
            int written = leased.deflate(target, Deflater.SYNC_FLUSH);
            out.writerIndex(out.writerIndex() + written);
            outputFull = written == writable;
        } while (outputFull || !leased.needsInput());
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (msg == START_OF_RESPONSE) {
            responseInProgress = true;
            promise.trySuccess();
        } else if (msg == END_OF_RESPONSE) {
            responseInProgress = false;
            releaseLease();
            promise.trySuccess();
        } else {
            super.write(ctx, msg, promise);
        }
    }

    @Override
    public void flush(ChannelHandlerContext ctx) throws Exception {
        super.flush(ctx);
        if (!responseInProgress) {
            releaseLease();
        }
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        super.handlerRemoved(ctx);
        releaseLease();
    }

    private void releaseLease() {
        // Every write is sync-flushed: the compressor holds no pending output and can be given back at any point
        if (leased != null) {
            pool.release(leased);
            leased = null;
        }
    }

    @VisibleForTesting
    boolean holdsCompressor() {
        return leased != null;
    }
}
