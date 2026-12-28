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

import static reactor.core.publisher.Sinks.EmitFailureHandler.FAIL_FAST;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.imap.api.ImapConstants;
import org.apache.james.imap.api.ImapMessage;
import org.apache.james.imap.api.ImapSessionState;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.decode.DecodingException;
import org.apache.james.imap.decode.ImapDecoder;
import org.apache.james.imap.decode.ImapRequestLineReader;
import org.apache.james.imap.message.request.CompressRequest;
import org.apache.james.imap.message.request.EnableRequest;
import org.apache.james.imap.message.request.IdleRequest;
import org.apache.james.imap.message.request.StartTLSRequest;
import org.apache.james.lifecycle.api.Disposable.LeakAware;
import org.apache.james.protocols.netty.AllButStartTlsLineBasedChannelHandler;
import org.apache.james.protocols.netty.CommandInjectionDetectedException;
import org.apache.james.protocols.netty.LineHandlerAware;

import com.github.fge.lambdas.Throwing;
import com.google.common.annotations.VisibleForTesting;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.TooLongFrameException;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * {@link ByteToMessageDecoder} which will decode via and {@link ImapDecoder} instance
 */
public class ImapRequestFrameDecoder extends ByteToMessageDecoder implements NettyConstants, LineHandlerAware {
    @VisibleForTesting
    static final String NEEDED_DATA = "NEEDED_DATA";
    static final String CONTINUATION_REQUESTS_SENT = "CONTINUATION_REQUESTS_SENT";
    private static final boolean RETRY = true;
    private static final String TRAILING_EOL_SIZE = "TRAILING_EOL_SIZE";
    private static final String SINK = "SINK";
    private static final String LITERAL_LINE_LENGTH = "LITERAL_LINE_LENGTH";
    private static final String FURTHER_SPOOLED_LITERALS = "FURTHER_SPOOLED_LITERALS";
    // Bytes of the command received before it was spooled to a file (eg its earlier literals), see uploadToAFile
    private static final String SPOOLED_FROM_PENDING = "SPOOLED_FROM_PENDING";
    private static final String SUBSCRIPTION = "SUBSCRIPTION";
    private static final String DEFLATE = "DEFLATE";
    public static final int UNAUTHENTICATE_LITERAL_MAX_SIZE = Optional.ofNullable(System.getProperty("james.imap.unauthenticated.literal.max.size"))
        .map(Integer::parseInt)
        .orElse(8192);

    // The most Netty reads at once, see AdaptiveRecvByteBufAllocator
    private static final int MAX_READ_SIZE = 65536;

    // Any command can follow an ENABLE, unlike an IDLE. A single read of compressed input can exceed this.
    private static final int MAX_INPUT_HELD_FOR_ENABLE = 1024 * 1024;

    private final ImapDecoder decoder;
    private final int inMemorySizeLimit;
    private final int literalSizeLimit;
    private final Deque<ChannelInboundHandlerAdapter> behaviourOverrides = new ConcurrentLinkedDeque<>();
    private final int maxFrameLength;
    private final AtomicBoolean framingEnabled = new AtomicBoolean(true);
    private ArrayList<byte[]> pending = new ArrayList<>();
    private boolean discardUntilEndOfLine = false;
    // Content of the literals of a rejected command, still to be skipped (RFC 7888 section 4)
    private long literalBytesToDiscard = 0;
    // Spots a non synchronizing literal announced at the end of the rejected line being discarded
    private final LiteralAnnouncementScanner rejectedLineScanner = new LiteralAnnouncementScanner();
    private final AtomicBoolean awaitingFileBackedLiteral = new AtomicBoolean(false);
    private boolean commandInjectionDetected = false;
    // Spooling a literal to a file failed: the connection is being closed
    private final AtomicBoolean spoolingFailed = new AtomicBoolean(false);
    private final Supplier<FileChunkConsumer> fileChunkConsumers;
    // Length of a line longer than maxFrameLength, being discarded up to its end, see rejectTooLongLine
    private long tooLongLineLength = -1;
    // The bytes after the reader index of this input known to hold no line end, so that a line received in many
    // segments is not searched again from its start on each of them. Forgotten as soon as the input is consumed.
    private ByteBuf scannedInput;
    private int scannedReaderIndex = -1;
    private int scannedWithoutLineEnd = 0;
    // Non synchronizing literal announced at the end of the line of a file-backed literal: discarded from the event
    // loop once that command is decoded
    private volatile Optional<Long> literalToDiscardAfterFileBackedCommand = Optional.empty();
    // IDLE hands the line following it (DONE) to the line handler it installs once it runs. It runs later than it is
    // decoded when it is queued behind a running request: what follows it is held back until then, otherwise DONE would
    // be decoded as a command, queued behind the IDLE it is meant to end.
    // ENABLE UTF8=ACCEPT changes how the mailbox names that follow it are decoded: what follows it is held back until it
    // ends, as RFC 5161 section 3.1 allows not to wait for its answer. See decodeHeldInput
    private final AtomicReference<ImapMessage> requestHoldingInput = new AtomicReference<>();
    private final AtomicBoolean readingSuspendedByHold = new AtomicBoolean(false);
    // The input held back is being decoded as commands, whatever the line handler and the request to hold it for
    private boolean decodingHeldCommands = false;
    // Too much input was held back: the connection is being closed
    private boolean tooMuchInputHeld = false;
    private volatile ChannelHandlerContext context;

    public ImapRequestFrameDecoder(ImapDecoder decoder, int inMemorySizeLimit, int literalSizeLimit, int maxFrameLength) {
        this(decoder, inMemorySizeLimit, literalSizeLimit, maxFrameLength, FileChunkConsumer::new);
    }

    @VisibleForTesting
    ImapRequestFrameDecoder(ImapDecoder decoder, int inMemorySizeLimit, int literalSizeLimit, int maxFrameLength, Supplier<FileChunkConsumer> fileChunkConsumers) {
        this.fileChunkConsumers = fileChunkConsumers;
        this.decoder = decoder;
        this.inMemorySizeLimit = inMemorySizeLimit;
        this.literalSizeLimit = literalSizeLimit;
        this.maxFrameLength = maxFrameLength;
    }

    private int literalSizeLimit(ImapSession session) {
        if (session == null) {
            return UNAUTHENTICATE_LITERAL_MAX_SIZE;
        }
        return switch (session.getState()) {
            case NON_AUTHENTICATED, LOGOUT -> UNAUTHENTICATE_LITERAL_MAX_SIZE;
            case AUTHENTICATED, SELECTED -> literalSizeLimit;
        };
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        this.context = ctx;
        super.handlerAdded(ctx);
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        ctx.channel().attr(FRAME_DECODE_ATTACHMENT_ATTRIBUTE_KEY).set(new ConcurrentHashMap<>());
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        Object subscription = ctx.channel().attr(FRAME_DECODE_ATTACHMENT_ATTRIBUTE_KEY).get()
            .get(SUBSCRIPTION);
        if (subscription instanceof Disposable) {
            ((Disposable) subscription).dispose();
        }
        super.channelInactive(ctx);
        // After the last decoding of what was still buffered
        scannedInput = null;
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        if (readingSuspendedByHold.get()) {
            // Input is held back: ByteToMessageDecoder would ask for more, as it decoded nothing, even though auto read
            // is off. What is buffered would not be bounded.
            discardSomeReadBytes();
            ctx.fireChannelReadComplete();
            return;
        }
        super.channelReadComplete(ctx);
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
        int readerIndex = in.readerIndex();
        try {
            decodeInput(ctx, in, out);
        } finally {
            if (in.readerIndex() != readerIndex) {
                scannedReaderIndex = -1;
            }
        }
    }

    /**
     * The number of bytes of the input before its next line end, -1 when there is none yet. Only the bytes received
     * since the previous search are searched.
     */
    int bytesBeforeLineEnd(ByteBuf in) {
        // Valid for the input it was computed on, as long as nothing was consumed from it since
        boolean sameInput = in == scannedInput && in.readerIndex() == scannedReaderIndex;
        int alreadyScanned = sameInput ? Math.min(scannedWithoutLineEnd, in.readableBytes()) : 0;
        int lineEnd = in.indexOf(in.readerIndex() + alreadyScanned, in.writerIndex(), (byte) '\n');
        scannedInput = in;
        scannedReaderIndex = in.readerIndex();
        if (lineEnd < 0) {
            scannedWithoutLineEnd = in.readableBytes();
            return -1;
        }
        scannedWithoutLineEnd = lineEnd - in.readerIndex();
        return lineEnd - in.readerIndex();
    }

    @SuppressWarnings("unchecked")
    private void decodeInput(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
        if (commandInjectionDetected || spoolingFailed.get() || tooMuchInputHeld) {
            // The connection is being closed: nothing it still holds is a command (eg the rest of a literal).
            in.skipBytes(in.readableBytes());
            return;
        }

        if (isCompressInFlight(ctx.channel()) && in.isReadable()) {
            rejectDataPipelinedAfterCompress(in);
        }

        ImapMessage holdingRequest = requestHoldingInput.get();
        // Commands sent before the line handler was installed, see decodeCommandsHeldForEnable
        boolean commandsHeld = decodingHeldCommands
            || (holdingRequest instanceof EnableRequest && readingSuspendedByHold.get());
        ChannelInboundHandlerAdapter override = behaviourOverrides.peekFirst();
        if (override != null && !commandsHeld) {
            // The FRAMER hands a too long line over: see rejectTooLongLine
            if (rejectTooLongLine(ctx, in)) {
                return;
            }
            // What follows a literal in its segment reaches this decoder unframed: hand one line over. The rest is
            // decoded right after, as the framer would hand it over: as commands when the handler popped itself
            // synchronously (eg IDLE DONE), to the same handler otherwise
            int endOfLine = bytesBeforeLineEnd(in);
            if (endOfLine < 0) {
                return;
            }
            override.channelRead(ctx, in.readSlice(endOfLine + 1));
            return;
        }

        if (holdingRequest != null && holdInput(ctx, in, holdingRequest)) {
            return;
        }

        if (literalBytesToDiscard > 0) {
            discardLiteralOfRejectedCommand(ctx, in);
            return;
        }

        if (discardUntilEndOfLine) {
            discardRestOfRejectedLine(ctx, in);
            return;
        }

        if (awaitingFileBackedLiteral.get()) {
            // What follows a literal spooled to a file waits for that command to be decoded,
            // so that commands keep their order. See resumeAfterFileBackedLiteral.
            return;
        }

        Map<String, Object> attachment = ctx.channel().attr(FRAME_DECODE_ATTACHMENT_ATTRIBUTE_KEY).get();

        if (tooLongLineLength >= 0 || (pending.isEmpty() && !attachment.containsKey(NEEDED_DATA))) {
            if (rejectTooLongLine(ctx, in)) {
                return;
            }
            if (bytesBeforeLineEnd(in) < 0) {
                // A line that follows a literal in its segment reaches this decoder unframed: as the framer
                // does, wait for its end, so that its length is checked whatever the segmentation.
                return;
            }
        }

        int readerIndex = in.readerIndex();

        ParseAttempt attempt = obtainReader(ctx, in, attachment, readerIndex);
        if (attempt == null) {
            return;
        }

        int readableBytes = in.readableBytes();
        Optional<ImapMessage> message = parseImapMessage(ctx, in, attachment, attempt, readerIndex);
        if (message.filter(StartTLSRequest.class::isInstance).isPresent()) {
            checkNoCommandInjection(ctx, in);
        }
        Optional<CompressRequest> compress = message.filter(CompressRequest.class::isInstance).map(CompressRequest.class::cast);
        if (compress.isPresent()) {
            checkNothingPipelinedAfterCompress(ctx, in, compress.get());
        }
        message.filter(decoded -> !decodingHeldCommands && holdsInput(ctx, decoded)).ifPresent(requestHoldingInput::set);
        if (message.isPresent() && in.readableBytes() == readableBytes) {
            // The command ended within `pending`, before reaching `in`. Netty forbids decoding a
            // message without reading anything, so hand it over directly, then decode what follows:
            // the rest of `pending` first, then `in`.
            ctx.fireChannelRead(message.get());
            if (!ctx.isRemoved()) {
                decodeInput(ctx, in, out);
            }
            return;
        }
        message.ifPresent(out::add);
    }

    private static boolean holdsInput(ChannelHandlerContext ctx, ImapMessage message) {
        return message instanceof IdleRequest
            || (message instanceof EnableRequest enable && enablesUtf8(ctx, enable));
    }

    private static boolean enablesUtf8(ChannelHandlerContext ctx, EnableRequest enable) {
        ImapSession session = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();
        return enable.getCapabilities().contains(ImapConstants.SUPPORTS_UTF8_ACCEPT)
            && session != null
            && !session.utf8Enabled();
    }

    /**
     * @return false when the input is not to be held back any longer, but decoded
     */
    private boolean holdInput(ChannelHandlerContext ctx, ByteBuf in, ImapMessage holdingRequest) {
        if (!in.isReadable()) {
            return true;
        }
        // Nothing more is read meanwhile, see channelReadComplete
        readingSuspendedByHold.set(true);
        ctx.channel().config().setAutoRead(false);

        // What was already read is at most a line the framer held and the read that completed it, unless it was
        // compressed: a single read can then inflate to a lot more.
        if (holdingRequest instanceof EnableRequest) {
            if (in.readableBytes() <= maxFrameLength + (long) MAX_INPUT_HELD_FOR_ENABLE) {
                return true;
            }
            // These are valid commands: rather than closing the connection, decode them ahead of ENABLE
            requestHoldingInput.compareAndSet(holdingRequest, null);
            decodeHeldInput();
            return false;
        }
        if (in.readableBytes() > maxFrameLength + (long) MAX_READ_SIZE) {
            tooMuchInputHeld = true;
            in.skipBytes(in.readableBytes());
            ctx.channel().writeAndFlush(Unpooled.wrappedBuffer("* BYE Too much data sent behind IDLE\r\n".getBytes(StandardCharsets.US_ASCII)))
                .addListener(ChannelFutureListener.CLOSE);
        }
        return true;
    }

    /**
     * A line longer than maxFrameLength is rejected here, whether framed or not: the FRAMER hands it over (see
     * {@link SwitchableLineBasedFrameDecoder}), and what follows a literal in its segment reaches this decoder without
     * being framed. So the outcome does not depend on how the stream was split into segments. As LineBasedFrameDecoder
     * (not failing fast) does, the line is discarded up to its end, then a {@link TooLongFrameException} is raised. A
     * non synchronizing literal announced at its end is discarded too.
     *
     * @return true when {@code in} starts with such a line, consumed by this call
     */
    private boolean rejectTooLongLine(ChannelHandlerContext ctx, ByteBuf in) throws IOException {
        int start = in.readerIndex();
        int endOfLine = bytesBeforeLineEnd(in);
        if (tooLongLineLength >= 0) {
            if (endOfLine < 0) {
                tooLongLineLength += in.readableBytes();
                rejectedLineScanner.scan(in, start, start + in.readableBytes());
                in.skipBytes(in.readableBytes());
            } else {
                long length = tooLongLineLength + endOfLine + 1;
                tooLongLineLength = -1;
                rejectedLineScanner.scan(in, start, start + endOfLine + 1);
                in.skipBytes(endOfLine + 1);
                onTooLongLineEnd(ctx, new TooLongFrameException("frame length exceeds " + maxFrameLength + ": " + length + " - discarded"));
            }
            return true;
        }
        if (endOfLine < 0) {
            if (lengthWithoutATrailingCr(in) > maxFrameLength) {
                tooLongLineLength = in.readableBytes();
                rejectedLineScanner.reset();
                rejectedLineScanner.scan(in, start, start + in.readableBytes());
                in.skipBytes(in.readableBytes());
                return true;
            }
            return false;
        }
        int length = endOfLine > 0 && in.getByte(start + endOfLine - 1) == '\r' ? endOfLine - 1 : endOfLine;
        if (length > maxFrameLength) {
            rejectedLineScanner.reset();
            rejectedLineScanner.scan(in, start, start + endOfLine + 1);
            in.skipBytes(endOfLine + 1);
            onTooLongLineEnd(ctx, new TooLongFrameException("frame length (" + length + ") exceeds the allowed maximum (" + maxFrameLength + ")"));
            return true;
        }
        return false;
    }

    /**
     * The length of a line whose LF has not been received yet: a last CR may be the start of its CRLF.
     */
    static int lengthWithoutATrailingCr(ByteBuf in) {
        int readable = in.readableBytes();
        return readable > 0 && in.getByte(in.writerIndex() - 1) == '\r' ? readable - 1 : readable;
    }

    /**
     * The client sends a non synchronizing literal announced at the end of the rejected line anyway: it is not a
     * command (RFC 7888 section 4).
     */
    private void onTooLongLineEnd(ChannelHandlerContext ctx, TooLongFrameException exception) throws IOException {
        // The session handler drops the session once told of the exception: the literal is discarded within its limits
        ImapSession session = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();
        ctx.fireExceptionCaught(exception);
        onRejectedLineEnd(session);
        if (literalBytesToDiscard > 0) {
            // Literal content is not split into lines
            disableFraming(ctx);
        }
    }

    /**
     * The FRAMER refuses a STARTTLS followed by other data, then any data until TLS is active.
     * But a segment that was not framed (after a literal, eg `a LOGIN {1+}`) reaches this decoder
     * whole: the commands it holds are decoded in a row, the FRAMER never sees them. Apply the
     * same rules here, otherwise plain text commands pipelined after STARTTLS would be processed
     * within the TLS session (CVE-2011-0411).
     */
    private void checkNoCommandInjection(ChannelHandlerContext ctx, ByteBuf in) {
        ImapSession session = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();
        if (session == null || session.needsCommandInjectionDetection()) {
            if (in.isReadable() || !pending.isEmpty()) {
                commandInjectionDetected = true;
                pending.clear();
                throw new CommandInjectionDetectedException("STARTTLS followed by pipelined data");
            }
            AllButStartTlsLineBasedChannelHandler.markStartTlsInFlight(ctx.channel());
        }
    }

    /**
     * RFC 4978 section 3: the bytes following COMPRESS DEFLATE are compressed, the inflater is only installed once the
     * command is answered. Thus nothing is read until then: the connection is closed when data follows COMPRESS
     * before its answer, in its segment (whether framed or not) or later. Unless COMPRESS is pipelined behind a running
     * request: it is then answered NO, see {@link NettyImapSession#startCompression}.
     */
    private void checkNothingPipelinedAfterCompress(ChannelHandlerContext ctx, ByteBuf in, CompressRequest compress) {
        ImapSession session = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();
        if (!compressionCanStart(session, compress)) {
            // Answered NO or BAD: the session goes on uncompressed
            return;
        }
        if (in.isReadable() || !pending.isEmpty() || framerHoldsData(ctx)) {
            if (ImapChannelUpstreamHandler.isExecutingRequest(ctx.channel()) || readingSuspendedByHold.get()) {
                // Pipelined behind a running request (eg LOGIN), or held back behind one that just ended (ENABLE): the
                // state it is decoded with depends on when that request changes it. Not held back, COMPRESS is answered
                // NO and what follows runs uncompressed.
                return;
            }
            rejectDataPipelinedAfterCompress(in);
        }
        ctx.channel().attr(COMPRESS_IN_FLIGHT_ATTRIBUTE_KEY).set(true);
    }

    private static boolean compressionCanStart(ImapSession session, CompressRequest compress) {
        return session != null
            && session.isCompressionSupported()
            && !session.isCompressionActive()
            && (session.getState() == ImapSessionState.AUTHENTICATED || session.getState() == ImapSessionState.SELECTED)
            && compress.getAlgorithm().equalsIgnoreCase(DEFLATE);
    }

    private boolean framerHoldsData(ChannelHandlerContext ctx) {
        return ctx.pipeline().get(FRAMER) instanceof SwitchableLineBasedFrameDecoder framer
            && framer.holdsData();
    }

    private void rejectDataPipelinedAfterCompress(ByteBuf in) {
        commandInjectionDetected = true;
        pending.clear();
        in.skipBytes(in.readableBytes());
        throw new CommandInjectionDetectedException("COMPRESS followed by pipelined data");
    }

    static boolean isCompressInFlight(Channel channel) {
        return Boolean.TRUE.equals(channel.attr(COMPRESS_IN_FLIGHT_ATTRIBUTE_KEY).get());
    }

    static void endCompressInFlight(Channel channel) {
        channel.attr(COMPRESS_IN_FLIGHT_ATTRIBUTE_KEY).set(false);
    }

    /**
     * One parse round: {@code reader} reads from {@code buffer}, whose first {@code pendingSize}
     * bytes come from {@link #pending} and whose tail is a view of Netty's cumulation.
     * {@code buffer} is null when the reader is backed by a file rather than by memory.
     */
    private record ParseAttempt(ImapRequestLineReader reader, int size, ByteBuf buffer, int pendingSize) {
    }

    private Optional<ImapMessage> parseImapMessage(ChannelHandlerContext ctx, ByteBuf in, Map<String, Object> attachment, ParseAttempt attempt, int readerIndex) throws IOException {
        ImapSession session = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();

        // check if the session was removed before to prevent a harmless NPE. See JAMES-1312
        // Also check if the session was logged out if so there is not need to try to decode it. See JAMES-1341
        if (session != null && session.getState() != ImapSessionState.LOGOUT) {
            try {
                attempt.reader().setUtf8Accept(session.utf8Enabled());

                ImapMessage message = decoder.decode(attempt.reader(), session);

                // if size is != -1 the case was a literal. if thats the case we
                // should not consume the line
                // See JAMES-1199
                // A rejected command is the exception: whatever is left of its line is not a
                // command of its own, wherever the parse stopped.
                if (attempt.size() == -1 || message instanceof StatusResponse) {
                    try {
                        consumeRestOfLine(session, attempt, message instanceof StatusResponse);
                    } catch (TooBigNonSynchronizingLiteralException e) {
                        // As when the rest of the line arrives in a later segment: the rejected command is
                        // answered before the connection is closed
                        attachment.clear();
                        ctx.fireChannelRead(message);
                        throw e;
                    }
                }
                if (message instanceof StatusResponse && attempt.buffer() != null) {
                    // The client sends the literals of a command whatever its outcome: they are not commands
                    Optional<ImapRequestLineReader.LiteralHeader> unreadLiteral = attempt.reader().unreadLiteral()
                        .filter(ImapRequestLineReader.LiteralHeader::isSentByTheClient);
                    if (unreadLiteral.isPresent()) {
                        if (!unreadLiteral.get().sizeAccepted()) {
                            // Rather than reading a literal bigger than accepted, answer and close the connection
                            rejectAndClose(ctx, (StatusResponse) message);
                            attachment.clear();
                            commitConsumedBytes(in, attempt);
                            return Optional.empty();
                        }
                        discardLiteral(session, unreadLiteral.get().size());
                    }
                }

                // A file-backed command is decoded outside of the event loop: its framing is set once it resumes,
                // see resumeAfterFileBackedLiteral
                if (attempt.buffer() != null) {
                    if (literalBytesToDiscard > 0) {
                        // Literal content is not split into lines
                        disableFraming(ctx);
                    } else {
                        enableFraming(ctx);
                    }
                }

                attachment.clear();
                commitConsumedBytes(in, attempt);
                return Optional.of(message);
            } catch (NettyImapRequestLineReader.NotEnoughDataException e) {
                // this exception was thrown because we don't have enough data yet
                if (attempt.reader() instanceof AbstractNettyImapRequestLineReader nettyReader) {
                    attachment.put(CONTINUATION_REQUESTS_SENT, nettyReader.continuationRequests());
                }
                requestMoreData(ctx, in, attachment, e, readerIndex);
            }
        } else {
            // Nothing is left to decode for this command
            attachment.clear();
            // The session was null so may be the case because the channel was already closed but there were still bytes in the buffer.
            // We now try to disconnect the client if still connected
            if (ctx.channel().isActive()) {
                ctx.channel().writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            }
        }
        return Optional.empty();
    }

    private void consumeRestOfLine(ImapSession session, ParseAttempt attempt, boolean rejected) throws IOException {
        ByteBuf buffer = attempt.buffer();
        if (buffer == null) {
            return;
        }
        // The parser of a rejected command may have read part of a literal announcement before refusing the
        // command (eg its '{'): look for it on the whole line, unless the reader knows of that literal already.
        boolean scanWholeLine = rejected && attempt.reader().unreadLiteral().isEmpty()
            && attempt.reader() instanceof NettyImapRequestLineReader;
        int restOfLineStart = buffer.readerIndex();
        int scanStart = scanWholeLine ? ((NettyImapRequestLineReader) attempt.reader()).lineStart() : restOfLineStart;
        int endOfLineSearchStart = attempt.reader() instanceof NettyImapRequestLineReader nettyReader ? nettyReader.literalContentEnd() : 0;
        if (endOfLineReached(buffer, endOfLineSearchStart)) {
            if (scanWholeLine) {
                rejectedLineScanner.scan(buffer, scanStart, restOfLineStart);
                onRejectedLineEnd(session);
            }
            return;
        }
        try {
            attempt.reader().consumeLine();
        } catch (NettyImapRequestLineReader.NotEnoughDataException e) {
            // The end of the line is still to come: drop it when it arrives, so that the commands
            // decoded do not depend on how the stream was split into segments.
            discardUntilEndOfLine = true;
        } catch (DecodingException e) {
            // The reader refuses to go further (eg the line length limit is exceeded): skip what is left
            // of the line without it, so that the outcome does not depend on what was already received.
            skipToEndOfLine(buffer, endOfLineSearchStart);
        }
        rejectedLineScanner.scan(buffer, scanStart, buffer.readerIndex());
        if (!discardUntilEndOfLine) {
            onRejectedLineEnd(session);
        }
    }

    /**
     * The skipped part of a rejected line can announce a non synchronizing literal (eg the rejected
     * command failed to parse an argument before it): the client sends its content without waiting.
     */
    private void onRejectedLineEnd(ImapSession session) throws IOException {
        Optional<Long> announcedSize = rejectedLineScanner.announcedLiteralSize();
        rejectedLineScanner.reset();
        if (announcedSize.isPresent()) {
            discardLiteral(session, announcedSize.get());
        }
    }

    private void rejectAndClose(ChannelHandlerContext ctx, StatusResponse response) {
        // The connection is going to be closed: nothing that follows is to be decoded
        literalBytesToDiscard = Long.MAX_VALUE;
        String command = Optional.ofNullable(response.getCommand())
            .map(imapCommand -> imapCommand.getName() + " ")
            .orElse("");
        String line = response.getTag().asString() + " BAD " + command + response.getTextKey().getDefaultValue() + "\r\n";
        ctx.channel().writeAndFlush(Unpooled.wrappedBuffer(line.getBytes(StandardCharsets.US_ASCII)))
            .addListener(ChannelFutureListener.CLOSE);
    }

    private static class TooBigNonSynchronizingLiteralException extends IOException {
        TooBigNonSynchronizingLiteralException(String message) {
            super(message);
        }
    }

    private IOException tooBigNonSynchronizingLiteral(String message) {
        // The connection is going to be closed: nothing that follows is to be decoded
        literalBytesToDiscard = Long.MAX_VALUE;
        return new TooBigNonSynchronizingLiteralException(message);
    }

    private void discardLiteral(ImapSession session, long size) throws IOException {
        int limit = literalSizeLimit(session);
        if (size > Integer.MAX_VALUE || (limit > 0 && size > limit)) {
            // Rather than reading it, close the connection
            throw tooBigNonSynchronizingLiteral("Non synchronizing literal of " + size + " bytes exceeds the literal size limit");
        }
        literalBytesToDiscard = size;
        if (size == 0) {
            // What follows the literal is the rest of the rejected command line
            discardUntilEndOfLine = true;
        }
    }

    private void discardLiteralOfRejectedCommand(ChannelHandlerContext ctx, ByteBuf in) {
        while (literalBytesToDiscard > 0 && !pending.isEmpty()) {
            byte[] first = pending.get(0);
            if (first.length <= literalBytesToDiscard) {
                pending.remove(0);
                literalBytesToDiscard -= first.length;
            } else {
                pending.set(0, Arrays.copyOfRange(first, (int) literalBytesToDiscard, first.length));
                literalBytesToDiscard = 0;
            }
        }
        int skipped = (int) Math.min(in.readableBytes(), literalBytesToDiscard);
        in.skipBytes(skipped);
        literalBytesToDiscard -= skipped;
        if (literalBytesToDiscard == 0) {
            // What follows the literal is the rest of the rejected command line
            discardUntilEndOfLine = true;
            enableFraming(ctx);
        }
    }

    private void skipToEndOfLine(ByteBuf buffer, int endOfLineSearchStart) {
        if (endOfLineReached(buffer, endOfLineSearchStart)) {
            return;
        }
        int endOfLine = buffer.bytesBefore((byte) '\n');
        if (endOfLine < 0) {
            buffer.skipBytes(buffer.readableBytes());
            discardUntilEndOfLine = true;
        } else {
            buffer.skipBytes(endOfLine + 1);
        }
    }

    /**
     * @param endOfLineSearchStart where the line feed ending the line may start: a line feed before it, such as the
     *                             last byte of a literal, does not end the line.
     */
    private boolean endOfLineReached(ByteBuf buffer, int endOfLineSearchStart) {
        return buffer.readerIndex() > endOfLineSearchStart && buffer.getByte(buffer.readerIndex() - 1) == '\n';
    }

    private void discardRestOfRejectedLine(ChannelHandlerContext ctx, ByteBuf in) throws IOException {
        int start = in.readerIndex();
        int endOfLine = in.bytesBefore((byte) '\n');
        if (endOfLine < 0) {
            in.skipBytes(in.readableBytes());
            rejectedLineScanner.scan(in, start, in.readerIndex());
        } else {
            in.skipBytes(endOfLine + 1);
            discardUntilEndOfLine = false;
            rejectedLineScanner.scan(in, start, in.readerIndex());
            onRejectedLineEnd(ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get());
            if (literalBytesToDiscard > 0) {
                disableFraming(ctx);
            }
        }
    }

    /**
     * The command may not have used everything it was offered: the tail can already be the next
     * pipelined command. Advance Netty's cumulation past what was actually consumed only, so the
     * remainder is decoded as a command of its own instead of being dropped (see #3144).
     *
     * The command can also end within {@link #pending}: what it did not use from there is kept,
     * to be decoded before `in`.
     */
    private void commitConsumedBytes(ByteBuf in, ParseAttempt attempt) {
        if (in != null && attempt.buffer() != null) {
            int consumed = attempt.buffer().readerIndex();
            in.skipBytes(Math.max(0, consumed - attempt.pendingSize()));
            pending.clear();
            if (consumed < attempt.pendingSize()) {
                byte[] leftover = new byte[attempt.pendingSize() - consumed];
                attempt.buffer().getBytes(consumed, leftover);
                pending.add(leftover);
            }
        } else {
            pending.clear();
        }
    }

    private void requestMoreData(ChannelHandlerContext ctx, ByteBuf in, Map<String, Object> attachment, NettyImapRequestLineReader.NotEnoughDataException notEnoughData, int readerIndex) {
        int neededData = notEnoughData.getNeededSize();
        attachment.put(TRAILING_EOL_SIZE, notEnoughData.getTrailingEolSize());
        // Everything we could offer was not enough, so the rest has to come from the network:
        // keep all of `in` and retry the whole parse once more bytes arrive.
        in.readerIndex(readerIndex);
        byte[] bytes = new byte[in.readableBytes()];
        in.readBytes(bytes);
        pending.add(bytes);

        // NEEDED_DATA keeps its historical meaning: how many bytes must still arrive from the
        // network, beyond everything now held in `pending`. The reader that threw counted from
        // the start of `pending`, so rebase to that delta - uploadToAFile()'s completion check
        // relies on it. UNKNOWN_SIZE is a sentinel, not a count: pass it through untouched.
        if (neededData == NettyImapRequestLineReader.NotEnoughDataException.UNKNOWN_SIZE) {
            attachment.put(NEEDED_DATA, neededData);
        } else {
            attachment.put(NEEDED_DATA, neededData - pending.stream().mapToInt(b -> b.length).sum());
        }

        // SwitchableDelimiterBasedFrameDecoder added further to JAMES-1436.
        disableFraming(ctx);
    }

    private ParseAttempt obtainReader(ChannelHandlerContext ctx, ByteBuf in, Map<String, Object> attachment, int readerIndex) throws IOException {
        // check if we failed before and if we already know how much data we
        // need to sucess next run
        final Object rawSize = attachment.get(NEEDED_DATA);
        boolean retry = rawSize != null;
        int size = retry ? (Integer) rawSize : NettyImapRequestLineReader.NotEnoughDataException.UNKNOWN_SIZE;

        // check if we have a inMemorySize limit and if so if the expected size will fit into it
        // Once a command is spooled to a file, its further literals go there too.
        boolean spooling = attachment.containsKey(SINK);
        if (spooling || (size != NettyImapRequestLineReader.NotEnoughDataException.UNKNOWN_SIZE
            && inMemorySizeLimit > 0 && inMemorySizeLimit < size)) {

            ImapSession session = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();
            int literalSizeLimit = literalSizeLimit(session);
            if (literalSizeLimit > 0 && size > literalSizeLimit) {
                throw new IOException("Attempt to write a too big chunk into a file. " + size + " and limit " + literalSizeLimit);
            }

            // ok seems like it will not fit in the memory limit so we
            // need to store it in a temporary file
            uploadToAFile(ctx, in, attachment, size, readerIndex);
            return null;
        }

        if (retry && !canMakeProgress(in, size, (Integer) attachment.getOrDefault(TRAILING_EOL_SIZE, 0))) {
            return null;
        }

        int pendingSize = pending.stream().mapToInt(bytes -> bytes.length).sum();
        ByteBuf buffer = pendingFollowedBy(in);
        ImapSession session = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();
        int continuationRequestsSent = (Integer) attachment.getOrDefault(CONTINUATION_REQUESTS_SENT, 0);
        ImapRequestLineReader reader = new NettyImapRequestLineReader(ctx.channel(), buffer, continuationRequestsSent, 0, literalSizeLimit(session), maxFrameLength);
        return new ParseAttempt(reader, size, buffer, pendingSize);
    }

    /**
     * Each attempt parses the command again from its start, its literals included: rather than on each segment
     * received, it is only done once the awaited literal is complete, or once the line that follows it is.
     *
     * @param needed what the previous attempt missed, see {@link #NEEDED_DATA}
     * @param trailingEolSize how much of it stands for the end of line expected after the literal: not waited for, as
     *                        it may as well be a bare LF
     */
    private boolean canMakeProgress(ByteBuf in, int needed, int trailingEolSize) {
        if (needed == NettyImapRequestLineReader.NotEnoughDataException.UNKNOWN_SIZE) {
            // A line longer than maxFrameLength is rejected by the reader, without waiting for its end
            return bytesBeforeLineEnd(in) >= 0 || in.readableBytes() > maxFrameLength;
        }
        return in.readableBytes() >= needed - trailingEolSize;
    }

    /**
     * What we kept from earlier rounds, followed by a *view* of what Netty holds now. Reading it
     * leaves `in` untouched, so a parse that fails costs nothing and a parse that succeeds can
     * hand back whatever it did not use - see {@link #commitConsumedBytes(ByteBuf, ParseAttempt)}.
     */
    private ByteBuf pendingFollowedBy(ByteBuf in) {
        ByteBuf[] parts = new ByteBuf[pending.size() + 1];
        for (int i = 0; i < pending.size(); i++) {
            parts[i] = Unpooled.wrappedBuffer(pending.get(i));
        }
        parts[pending.size()] = in.slice(in.readerIndex(), in.readableBytes());
        return Unpooled.wrappedBuffer(parts);
    }

    private void uploadToAFile(ChannelHandlerContext ctx, ByteBuf in, Map<String, Object> attachment, int size, int readerIndex) throws IOException {
        Pair<Sinks.Many<byte[]>, AtomicInteger> sink;

        // check if we have created a temporary file already or if
        // we need to create a new one
        if (attachment.containsKey(SINK)) {
            sink = (Pair<Sinks.Many<byte[]>, AtomicInteger>) attachment.get(SINK);
        } else {
            sink = Pair.of(Sinks.many().unicast().onBackpressureBuffer(), new AtomicInteger(0));
            attachment.put(SINK, sink);

            FileChunkConsumer fileChunkConsumer = fileChunkConsumers.get();
            Disposable subscribe = sink.getLeft().asFlux()
                .publishOn(Schedulers.boundedElastic())
                .subscribe(fileChunkConsumer,
                    e -> {
                        // What is still to come of the literal is not a command: drop everything from now on, the
                        // connection is closed on that error
                        spoolingFailed.set(true);
                        fileChunkConsumer.discard();
                        ctx.executor().execute(() -> {
                            attachment.clear();
                            ctx.fireExceptionCaught(e);
                        });
                    },
                    () -> {
                        fileChunkConsumer.finalizeDataTransfer();
                        NettyStreamImapRequestLineReader reader = new NettyStreamImapRequestLineReader(ctx.channel(), fileChunkConsumer.getFile(), RETRY, maxFrameLength);

                        // Remove ongoing subscription: now on lifecycle of the message will be managed by ImapChannelUpstreamHandler.
                        // Not doing this causes IDLEd IMAP connections to clear IMAP append literal while they are processed.
                        Object removed = attachment.remove(SUBSCRIPTION);
                        try {
                            Optional<ImapMessage> message = parseImapMessage(ctx, null, attachment,
                                new ParseAttempt(reader, size, null, 0), readerIndex);
                            // The temp file is only handed over when the decoded command can release it
                            // (APPEND, REPLACE). A BAD response, or a session that went away while the
                            // literal was being buffered, leaves nobody to do it.
                            boolean isNotClosable = message.filter(Closeable.class::isInstance).isEmpty();
                            if (isNotClosable) {
                                reader.close();
                                fileChunkConsumer.discard();
                            } else if (!reader.hasDeferredEndOfLine()) {
                                // Only the message data of an APPEND (not its UTF8 form) reads the end of its line
                                // from the reader once processed
                                reader.close();
                            }
                            message.ifPresent(ctx::fireChannelRead);
                        } catch (Exception e) {
                            closeQuietly(reader);
                            attachment.clear();
                            if (removed instanceof Disposable) {
                                ((Disposable) removed).dispose();
                            }
                            ctx.fireExceptionCaught(e);
                        }
                        resumeAfterFileBackedLiteral(ctx);
                    });
            attachment.put(SUBSCRIPTION, (Disposable) () -> {
                // Clear the file if the connection is reset while buffering the litteral.
                subscribe.dispose();
                fileChunkConsumer.discard();
            });

            attachment.put(SPOOLED_FROM_PENDING, pending.stream().mapToInt(bytes -> bytes.length).sum());
            pending.forEach(bytes -> sink.getLeft().emitNext(bytes, FAIL_FAST));
            pending.clear();
        }
        if (spoolingFailed.get()) {
            in.skipBytes(in.readableBytes());
            return;
        }
        int readableBytes = in.readableBytes();
        byte[] bytes = new byte[readableBytes];
        // Only consume what belongs to the literal and its line: the rest stays in Netty's
        // cumulation, to be decoded once this command is.
        in.getBytes(in.readerIndex(), bytes);
        int received = sink.getRight().get();
        // size counts the CRLF ending the line, but it may as well be a bare LF: it can not be counted on
        int literalSize = size - (Integer) attachment.getOrDefault(TRAILING_EOL_SIZE, 0);
        int literalBytes = Math.min(readableBytes, Math.max(0, literalSize - received));
        boolean literalSpooled = received + literalBytes >= literalSize;
        int accepted = literalBytes;
        boolean lineEnded = false;
        boolean lineTooLong = false;
        if (literalSpooled) {
            // The file holds the whole command: what follows the literal up to the end of its line goes there too
            // (eg the next entries of a SETMETADATA), so that the command decoded does not depend on where its
            // literal is held.
            int lineLength = (Integer) attachment.getOrDefault(LITERAL_LINE_LENGTH, 0);
            int endOfLine = indexOfLineFeed(bytes, literalBytes);
            int lineEnd = endOfLine < 0 ? readableBytes : endOfLine + 1;
            int lineBytes = Math.min(lineEnd - literalBytes, Math.max(0, maxFrameLength - lineLength));
            accepted = literalBytes + lineBytes;
            lineEnded = endOfLine >= 0 && accepted == lineEnd;
            lineTooLong = !lineEnded && lineLength + lineBytes >= maxFrameLength;
            if (lineLength == 0) {
                rejectedLineScanner.reset();
            }
            attachment.put(LITERAL_LINE_LENGTH, lineLength + lineBytes);
            // Spots a further literal announced at the end of the line. Should the line be too long, the scanner
            // goes on with the rest of the line, discarded by discardRestOfRejectedLine.
            rejectedLineScanner.scan(in, in.readerIndex() + literalBytes, in.readerIndex() + accepted);
        }
        in.skipBytes(accepted);
        sink.getLeft().emitNext(accepted == readableBytes ? bytes : Arrays.copyOf(bytes, accepted), FAIL_FAST);
        sink.getRight().addAndGet(accepted);
        if (lineEnded && spoolFurtherLiteral(ctx, attachment, sink.getRight().get())) {
            // The command goes on with that literal: wait for it
            return;
        }
        if (lineEnded || lineTooLong) {
            if (lineTooLong) {
                // The command will be rejected: drop the rest of that line.
                discardUntilEndOfLine = true;
            }
            awaitingFileBackedLiteral.set(true);
            if (lineEnded) {
                // A further non synchronizing literal ends the line, beyond what can be spooled: the file holds the
                // command up to its announcement only, so the command is rejected, and the client sends that literal
                // anyway. It is not a command.
                literalToDiscardAfterFileBackedCommand = rejectedLineScanner.announcedLiteralSize();
                rejectedLineScanner.reset();
            }
            sink.getLeft().tryEmitComplete();
        }
    }

    /**
     * A further literal announced at the end of the line of a file-backed literal belongs to the same command: spool it,
     * and the rest of its line, to the same file, as the command would be decoded in memory. A synchronizing literal
     * gets its continuation request.
     *
     * @param received what was spooled so far from the network, see {@link #uploadToAFile}
     * @return false when there is no such literal, or when it exceeds the limits: the command is then decoded as
     * spooled so far, and rejected.
     */
    private boolean spoolFurtherLiteral(ChannelHandlerContext ctx, Map<String, Object> attachment, int received) {
        Optional<Long> nonSynchronizing = rejectedLineScanner.announcedLiteralSize();
        Optional<Long> synchronizing = rejectedLineScanner.announcedSynchronizingLiteralSize();
        Optional<Long> announced = nonSynchronizing.or(() -> synchronizing);
        if (announced.isEmpty()) {
            return false;
        }
        long needed = received + announced.get();
        // As in memory, the limit applies to the whole command so far
        long commandSize = needed + (Integer) attachment.getOrDefault(SPOOLED_FROM_PENDING, 0);
        int limit = literalSizeLimit(ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get());
        int furtherLiterals = (Integer) attachment.getOrDefault(FURTHER_SPOOLED_LITERALS, 0);
        if (commandSize > Integer.MAX_VALUE
            || (limit > 0 && commandSize > limit)
            || furtherLiterals >= NettyImapRequestLineReader.MAXIMUM_LITERAL_COUNT) {
            return false;
        }
        rejectedLineScanner.reset();
        attachment.put(FURTHER_SPOOLED_LITERALS, furtherLiterals + 1);
        attachment.put(NEEDED_DATA, (int) needed);
        attachment.put(TRAILING_EOL_SIZE, 0);
        attachment.put(LITERAL_LINE_LENGTH, 0);
        if (synchronizing.isPresent()) {
            // Unlike in memory, the continuation request is sent before the command is parsed: the client may then send
            // the literal of a command that turns out to be rejected. It is spooled with the command, and dropped with it.
            ctx.channel().writeAndFlush(Unpooled.wrappedBuffer("+ Ok\r\n".getBytes(StandardCharsets.US_ASCII)));
        }
        return true;
    }

    /**
     * Decode the bytes received after a file-backed literal once its command was handed over,
     * from the event loop and after it, so that the commands keep their order.
     */
    private void resumeAfterFileBackedLiteral(ChannelHandlerContext ctx) {
        ctx.executor().execute(() -> {
            awaitingFileBackedLiteral.set(false);
            if (!ctx.isRemoved() && ctx.channel().isActive()) {
                try {
                    Optional<Long> literalToDiscard = literalToDiscardAfterFileBackedCommand;
                    literalToDiscardAfterFileBackedCommand = Optional.empty();
                    if (literalToDiscard.isPresent()) {
                        discardLiteral(ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get(), literalToDiscard.get());
                    }
                    if (literalBytesToDiscard > 0) {
                        // Literal content is not split into lines
                        disableFraming(ctx);
                    } else if (!discardUntilEndOfLine) {
                        enableFraming(ctx);
                    }
                    channelRead(ctx, Unpooled.EMPTY_BUFFER);
                } catch (Exception e) {
                    ctx.fireExceptionCaught(e);
                }
            }
        });
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException e) {
            //ignore exception during close
        }
    }

    private static int indexOfLineFeed(byte[] bytes, int from) {
        for (int i = from; i < bytes.length; i++) {
            if (bytes[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    public static class FileHolderInner extends LeakAware.Resource {
        public static FileHolderInner create() throws IOException {
            return new FileHolderInner(Files.createTempFile("imap-literal", ".tmp").toFile());
        }

        private final File file;

        private FileHolderInner(File file) {
            super("ImapRequestFrameDecoder.FileHolder", () -> FileUtils.deleteQuietly(file));
            this.file = file;
        }

        public File getFile() {
            return file;
        }
    }

    public static class FileHolder extends LeakAware<FileHolderInner> {
        public static FileHolder create() throws IOException {
            return new FileHolder(FileHolderInner.create());
        }

        private final FileHolderInner file;

        private FileHolder(FileHolderInner file) {
            super(file);
            this.file = file;
        }

        public File getFile() {
            return file.file;
        }

    }

    static class FileChunkConsumer implements Consumer<byte[]> {
        private final AtomicBoolean initialized = new AtomicBoolean(false);
        private OutputStream outputStream;
        private FileHolder file;

        public FileHolder getFile() {
            return file;
        }

        @Override
        public void accept(byte[] next) {
            if (!initialized.get()) {
                initialize();
            }

            writeChunk(next);
        }

        private void initialize() {
            try {
                file = FileHolder.create();
                outputStream = new FileOutputStream(file.getFile(), true);
                initialized.set(true);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

        private void writeChunk(byte[] next) {
            try {
                outputStream.write(next);
            } catch (Exception e) {
                try {
                    outputStream.close();
                } catch (IOException ignored) {
                    //ignore exception during close
                }
                throw new RuntimeException(e);
            }
        }


        private void finalizeDataTransfer() {
            try {
                outputStream.flush();
                outputStream.close();
            } catch (IOException ignored) {
                //ignore exception during close
            }
        }

        void discard() {
            Mono.fromRunnable(Throwing.runnable(() -> {
                if (outputStream != null) {
                    outputStream.close();
                }
                if (file != null) {
                    file.dispose();
                }
            })).subscribeOn(Schedulers.boundedElastic())
                .subscribe();
        }
    }

    public void disableFraming(ChannelHandlerContext ctx) {
        if (framingEnabled.getAndSet(false)) {
            ctx.channel().pipeline().replace(FRAMER, FRAMER, new ChannelInboundHandlerAdapter() {

            });
        }
    }

    public void enableFraming(ChannelHandlerContext ctx) {
        if (!framingEnabled.getAndSet(true)) {
            ctx.channel().pipeline().replace(FRAMER, FRAMER,
                new SwitchableLineBasedFrameDecoder(ctx.channel().pipeline(), maxFrameLength, false));
        }
    }

    @Override
    public void pushLineHandler(ChannelInboundHandlerAdapter lineHandlerUpstreamHandler) {
        behaviourOverrides.addFirst(lineHandlerUpstreamHandler);
        ImapMessage holdingRequest = requestHoldingInput.get();
        if (holdingRequest instanceof IdleRequest) {
            // The IDLE now runs: the line following it goes to its line handler
            requestHoldingInput.compareAndSet(holdingRequest, null);
            decodeHeldInput();
        } else if (holdingRequest != null) {
            decodeCommandsHeldForEnable(holdingRequest);
        }
    }

    /**
     * An ENABLE installs no line handler: a request it is queued behind did (eg the challenge of an AUTHENTICATE), and
     * waits for the answer of the client. What is held back was sent before that challenge, it is not that answer:
     * decode it as commands without waiting for ENABLE any longer, so that the connection is read again. When nothing is
     * held back, the answer goes to the line handler and what follows it is held back until ENABLE ends.
     */
    private void decodeCommandsHeldForEnable(ImapMessage enable) {
        ChannelHandlerContext ctx = context;
        if (ctx == null) {
            return;
        }
        ctx.executor().execute(() -> {
            if (readingSuspendedByHold.get() && requestHoldingInput.compareAndSet(enable, null)) {
                decodingHeldCommands = true;
                try {
                    decodeHeldInputNow(ctx);
                } finally {
                    decodingHeldCommands = false;
                }
            }
        });
    }

    /**
     * This request ended (or is discarded): what follows it, if still held back, is decoded as commands. It is the case
     * of an ENABLE UTF8=ACCEPT, and of an IDLE that did not install its line handler, eg it was rejected.
     */
    static void endInputHold(Channel channel, Object message) {
        if (message instanceof ImapMessage request
            && channel.pipeline().get(REQUEST_DECODER) instanceof ImapRequestFrameDecoder decoder
            && decoder.requestHoldingInput.compareAndSet(request, null)) {
            decoder.decodeHeldInput();
        }
    }

    /**
     * Whether reading the connection is suspended as input is held back, see {@link #holdInput}. To be called from the
     * event loop.
     */
    static boolean isReadingSuspendedByHold(Channel channel) {
        return channel.pipeline().get(REQUEST_DECODER) instanceof ImapRequestFrameDecoder decoder
            && decoder.readingSuspendedByHold.get();
    }

    private void decodeHeldInput() {
        ChannelHandlerContext ctx = context;
        if (ctx == null) {
            return;
        }
        ctx.executor().execute(() -> decodeHeldInputNow(ctx));
    }

    private void decodeHeldInputNow(ChannelHandlerContext ctx) {
        if (ctx.isRemoved() || !ctx.channel().isActive()) {
            return;
        }
        try {
            channelRead(ctx, Unpooled.EMPTY_BUFFER);
        } catch (Exception e) {
            ctx.fireExceptionCaught(e);
        }
        // Unless a request that was held back holds back what follows it in turn
        if (requestHoldingInput.get() == null
            && readingSuspendedByHold.getAndSet(false)
            && !ImapChannelUpstreamHandler.isReadingSuspended(ctx.channel())) {
            ctx.channel().config().setAutoRead(true);
        }
    }

    @Override
    public void popLineHandler() {
        if (!behaviourOverrides.isEmpty()) {
            behaviourOverrides.removeFirst();
        }
    }
}
