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

import static org.apache.james.imap.api.process.ImapSession.MDC_KEY;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

import org.apache.james.core.Username;
import org.apache.james.imap.api.ConnectionCheck;
import org.apache.james.imap.api.ImapConstants;
import org.apache.james.imap.api.ImapMessage;
import org.apache.james.imap.api.ImapSessionState;
import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.process.ImapProcessor;
import org.apache.james.imap.api.process.ImapSaslExchangeTracker;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.api.process.ImapSession.SessionId;
import org.apache.james.imap.encode.ImapEncoder;
import org.apache.james.imap.encode.base.ImapResponseComposerImpl;
import org.apache.james.imap.main.ResponseEncoder;
import org.apache.james.imap.message.request.AbstractImapRequest;
import org.apache.james.imap.message.request.CompressRequest;
import org.apache.james.imap.message.request.StartTLSRequest;
import org.apache.james.imap.message.response.ImmutableStatusResponse;
import org.apache.james.metrics.api.Metric;
import org.apache.james.protocols.netty.AllButStartTlsLineBasedChannelHandler;
import org.apache.james.protocols.netty.Encryption;
import org.apache.james.util.MDCBuilder;
import org.apache.james.util.ReactorUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.google.common.base.Preconditions;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.group.ChannelGroup;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.ssl.NotSslRecordException;
import io.netty.util.Attribute;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * {@link ChannelInboundHandlerAdapter} which handles IMAP
 */
@ChannelHandler.Sharable
public class ImapChannelUpstreamHandler extends ChannelInboundHandlerAdapter implements NettyConstants {
    private static final Logger LOGGER = LoggerFactory.getLogger(ImapChannelUpstreamHandler.class);

    public static class ImapChannelUpstreamHandlerBuilder {
        private String hello;
        private Encryption secure;
        private boolean compress;
        private ImapProcessor processor;
        private ImapEncoder encoder;
        private ImapMetrics imapMetrics;
        private boolean ignoreIDLEUponProcessing;
        private Duration heartbeatInterval;
        private ReactiveThrottler reactiveThrottler;
        private Set<ConnectionCheck> connectionChecks;
        private boolean proxyRequired;
        private ChannelGroup imapChannelGroup;
        private int maxPipelinedRequests = DEFAULT_MAX_PIPELINED_REQUESTS;
        private int maxPipelinedRequestsBeforeClosing = DEFAULT_MAX_PIPELINED_REQUESTS_BEFORE_CLOSING;

        public ImapChannelUpstreamHandlerBuilder reactiveThrottler(ReactiveThrottler reactiveThrottler) {
            this.reactiveThrottler = reactiveThrottler;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder hello(String hello) {
            this.hello = hello;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder secure(Encryption secure) {
            this.secure = secure;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder compress(boolean compress) {
            this.compress = compress;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder processor(ImapProcessor processor) {
            this.processor = processor;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder encoder(ImapEncoder encoder) {
            this.encoder = encoder;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder connectionChecks(Set<ConnectionCheck> connectionChecks) {
            this.connectionChecks = connectionChecks;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder imapMetrics(ImapMetrics imapMetrics) {
            this.imapMetrics = imapMetrics;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder ignoreIDLEUponProcessing(boolean ignoreIDLEUponProcessing) {
            this.ignoreIDLEUponProcessing = ignoreIDLEUponProcessing;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder heartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder proxyRequired(boolean proxyRequired) {
            this.proxyRequired = proxyRequired;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder imapChannelGroup(ChannelGroup imapChannelGroup) {
            this.imapChannelGroup = imapChannelGroup;
            return this;
        }

        public ImapChannelUpstreamHandlerBuilder maxPipelinedRequests(int maxPipelinedRequests, int maxPipelinedRequestsBeforeClosing) {
            Preconditions.checkArgument(maxPipelinedRequests > 0, "maxPipelinedRequests must be strictly positive");
            Preconditions.checkArgument(maxPipelinedRequestsBeforeClosing >= maxPipelinedRequests,
                "maxPipelinedRequestsBeforeClosing must be greater than or equal to maxPipelinedRequests");
            this.maxPipelinedRequests = maxPipelinedRequests;
            this.maxPipelinedRequestsBeforeClosing = maxPipelinedRequestsBeforeClosing;
            return this;
        }

        public ImapChannelUpstreamHandler build() {
            return new ImapChannelUpstreamHandler(hello, processor, encoder, compress, secure, imapMetrics, ignoreIDLEUponProcessing, (int) heartbeatInterval.toSeconds(), reactiveThrottler, connectionChecks, proxyRequired, imapChannelGroup,
                maxPipelinedRequests, maxPipelinedRequestsBeforeClosing);
        }
    }

    /**
     * Once this many requests of a connection are waiting for the request in flight, the socket is no longer read
     * until they are processed.
     */
    public static final int DEFAULT_MAX_PIPELINED_REQUESTS = 128;
    /**
     * A single read can still decode many requests, especially with COMPRESS. Past this many waiting requests, the
     * connection is closed.
     */
    public static final int DEFAULT_MAX_PIPELINED_REQUESTS_BEFORE_CLOSING = 4096;

    static class ImapLinerarizer {
        final AtomicBoolean isExecutingRequest = new AtomicBoolean(false);
        private final ConcurrentLinkedQueue<Object> throttled = new ConcurrentLinkedQueue<>();
        private final AtomicInteger throttledCount = new AtomicInteger(0);
        private final AtomicBoolean readSuspended = new AtomicBoolean(false);
        private final AtomicBoolean closing = new AtomicBoolean(false);

        int enqueue(Object message) {
            throttled.add(message);
            return throttledCount.incrementAndGet();
        }

        Object poll() {
            Object message = throttled.poll();
            if (message != null) {
                throttledCount.decrementAndGet();
            }
            return message;
        }
    }

    /**
     * Flushes in one event loop task: the buffer of the composer is written then reset without the event loop running
     * in between (a continuation line of AUTHENTICATE answers with the same composer).
     */
    private static void flushOnEventLoop(ChannelHandlerContext ctx, ImapResponseComposerImpl response) throws IOException {
        flushOnEventLoop(ctx, response, false);
    }

    /**
     * @param endOfResponse the tagged response is part of what is flushed: the compressor of the connection is given
     *                      back in the same event loop task, before the next request can start
     */
    private static void flushOnEventLoop(ChannelHandlerContext ctx, ImapResponseComposerImpl response, boolean endOfResponse) throws IOException {
        try {
            if (ctx.channel().eventLoop().inEventLoop()) {
                flush(ctx, response, endOfResponse);
                return;
            }
            ctx.channel().eventLoop().submit(() -> {
                flush(ctx, response, endOfResponse);
                return null;
            }).syncUninterruptibly();
        } catch (Exception e) {
            // The responses are lost: the client would wait for them forever, and the next commands must not run
            LOGGER.error("Failed to write IMAP responses, closing the connection", e);
            ctx.channel().close();
            throw e;
        }
    }

    private static void flush(ChannelHandlerContext ctx, ImapResponseComposerImpl response, boolean endOfResponse) throws IOException {
        response.flush();
        if (endOfResponse) {
            // Before the next request starts: its responses must not reference this one
            DeflateEncoder.endResponse(ctx.channel());
        }
    }

    private void resumeReadingIfDrained(ChannelHandlerContext ctx, ImapLinerarizer linearizer) {
        if (linearizer.throttledCount.get() < maxPipelinedRequests) {
            resumeReading(ctx.channel());
        }
    }

    /**
     * Whether a request of this connection is running: those decoded after it run once it is answered, the session
     * state they are decoded with may change until then (eg LOGIN). Cleared only after its responses are written.
     */
    static boolean isExecutingRequest(Channel channel) {
        return Optional.ofNullable(channel.attr(LINEARIZER_ATTRIBUTE_KEY).get())
            .map(linearizer -> linearizer.isExecutingRequest.get())
            .orElse(false);
    }

    /**
     * Resumes reading the connection if it was suspended because of too many pipelined requests.
     */
    static void resumeReading(Channel channel) {
        Optional.ofNullable(channel.attr(LINEARIZER_ATTRIBUTE_KEY).get())
            .filter(linearizer -> !linearizer.closing.get())
            .filter(linearizer -> linearizer.readSuspended.compareAndSet(true, false))
            .ifPresent(linearizer -> channel.eventLoop().execute(() -> {
                // Otherwise reading resumes once the input held back is decoded
                if (!ImapRequestFrameDecoder.isReadingSuspendedByHold(channel)) {
                    channel.config().setAutoRead(true);
                }
            }));
    }

    /**
     * Whether reading the connection is suspended because of too many pipelined requests, or as it is being closed.
     */
    static boolean isReadingSuspended(Channel channel) {
        return Optional.ofNullable(channel.attr(LINEARIZER_ATTRIBUTE_KEY).get())
            .map(linearizer -> linearizer.readSuspended.get() || linearizer.closing.get())
            .orElse(false);
    }

    private static void discardPendingRequests(ChannelHandlerContext ctx) {
        Optional.ofNullable(ctx.channel().attr(LINEARIZER_ATTRIBUTE_KEY).get())
            .ifPresent(linearizer -> {
                Object queued;
                while ((queued = linearizer.poll()) != null) {
                    ImapRequestFrameDecoder.endInputHold(ctx.channel(), queued);
                    closeQuietly(queued);
                }
            });
        resumeReading(ctx.channel());
    }

    private void closeUponTooManyQueuedRequests(ChannelHandlerContext ctx, ImapLinerarizer linearizer) {
        linearizer.closing.set(true);
        ctx.channel().config().setAutoRead(false);
        LOGGER.warn("Closing IMAP connection: {} pipelined requests are waiting", maxPipelinedRequestsBeforeClosing);
        discardPendingRequests(ctx);
        ctx.channel().writeAndFlush(Unpooled.wrappedBuffer("* BYE Too many pipelined requests\r\n".getBytes(StandardCharsets.US_ASCII)))
            .addListener(ChannelFutureListener.CLOSE);
    }

    private static void closeQuietly(Object message) {
        if (message instanceof Closeable) {
            try {
                ((Closeable) message).close();
            } catch (IOException e) {
                LOGGER.info("Failed to release the resources of a discarded IMAP request", e);
            }
        }
    }

    public static ImapChannelUpstreamHandlerBuilder builder() {
        return new ImapChannelUpstreamHandlerBuilder();
    }

    private final String hello;
    private final Encryption secure;
    private final boolean compress;
    private final ImapProcessor processor;
    private final ImapEncoder encoder;
    private final ImapHeartbeatHandler heartbeatHandler;
    private final Metric imapConnectionsMetric;
    private final Metric imapCommandsMetric;
    private final boolean ignoreIDLEUponProcessing;
    private final ReactiveThrottler reactiveThrottler;
    private final Set<ConnectionCheck> connectionChecks;
    private final boolean proxyRequired;
    private final ChannelGroup imapChannelGroup;
    private final int maxPipelinedRequests;
    private final int maxPipelinedRequestsBeforeClosing;

    public ImapChannelUpstreamHandler(String hello, ImapProcessor processor, ImapEncoder encoder, boolean compress,
                                      Encryption secure, ImapMetrics imapMetrics, boolean ignoreIDLEUponProcessing, int heartbeatIntervalSeconds, ReactiveThrottler reactiveThrottler,
                                      Set<ConnectionCheck> connectionChecks, boolean proxyRequired, ChannelGroup imapChannelGroup,
                                      int maxPipelinedRequests, int maxPipelinedRequestsBeforeClosing) {
        this.hello = hello;
        this.processor = processor;
        this.encoder = encoder;
        this.secure = secure;
        this.compress = compress;
        this.imapConnectionsMetric = imapMetrics.getConnectionsMetric();
        this.imapCommandsMetric = imapMetrics.getCommandsMetric();
        this.ignoreIDLEUponProcessing = ignoreIDLEUponProcessing;
        this.heartbeatHandler = new ImapHeartbeatHandler(heartbeatIntervalSeconds, heartbeatIntervalSeconds, heartbeatIntervalSeconds);
        this.reactiveThrottler = reactiveThrottler;
        this.connectionChecks = connectionChecks;
        this.proxyRequired = proxyRequired;
        this.imapChannelGroup = imapChannelGroup;
        this.maxPipelinedRequests = maxPipelinedRequests;
        this.maxPipelinedRequestsBeforeClosing = maxPipelinedRequestsBeforeClosing;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        imapChannelGroup.add(ctx.channel());
        SessionId sessionId = SessionId.generate();
        ImapSession imapsession = new NettyImapSession(ctx.channel(), secure, compress, sessionId);
        ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).set(imapsession);
        ctx.channel().attr(REQUEST_COUNTER).set(new AtomicLong());
        ctx.channel().attr(LINEARIZER_ATTRIBUTE_KEY).set(new ImapLinerarizer());
        MDCBuilder boundMDC = IMAPMDCContext.boundMDC(ctx)
            .addToContext(MDCBuilder.SESSION_ID, sessionId.asString());
        imapsession.setAttribute(MDC_KEY, boundMDC);

        // No command is read before the connection checks accept the connection
        ctx.channel().config().setAutoRead(false);
        performConnectionCheck(imapsession.getRemoteAddress())
            .then(Mono.fromRunnable(() -> ctx.executor().execute(Throwing.runnable(() -> acceptConnection(ctx, imapsession)))))
            .subscribe(any -> {

            }, error -> ctx.executor().execute(() -> ctx.pipeline().fireExceptionCaught(error)));
    }

    private void acceptConnection(ChannelHandlerContext ctx, ImapSession imapsession) throws Exception {
        try (Closeable closeable = mdc(imapsession).build()) {
            InetSocketAddress address = (InetSocketAddress) ctx.channel().remoteAddress();
            LOGGER.info("Connection established from {}", address.getAddress().getHostAddress());
            imapConnectionsMetric.increment();

            ChannelImapResponseWriter writer = new ChannelImapResponseWriter(ctx.channel(), imapsession);
            ImapResponseComposerImpl response = new ImapResponseComposerImpl(writer);
            // write hello to client
            response.untagged().message("OK").message(hello).end();
            response.flush();
            super.channelActive(ctx);
            ctx.channel().config().setAutoRead(true);
        }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        if (ctx.channel().isWritable()) {
            Optional.ofNullable(ctx.channel().attr(BACKPRESSURE_CALLBACK).get())
                .ifPresent(Runnable::run);
        }
    }

    private Mono<Void> performConnectionCheck(InetSocketAddress clientIp) {
        if (!connectionChecks.isEmpty() && !proxyRequired) {
            return Flux.fromIterable(connectionChecks)
                .concatMap(connectionCheck -> connectionCheck.validate(clientIp))
                .then();
        }
        return Mono.empty();
    }

    private MDCBuilder mdc(ChannelHandlerContext ctx) {
        ImapSession maybeSession = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();

        return mdc(maybeSession);
    }

    private MDCBuilder mdc(ImapSession imapSession) {
        return Optional.ofNullable(imapSession)
            .map(ImapSession::mdc)
            .orElseGet(MDCBuilder::create);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        // remove the stored attribute for the channel to free up resources
        // See JAMES-1195
        imapChannelGroup.remove(ctx.channel());
        ImapSession imapSession = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).getAndSet(null);
        try (Closeable closeable = mdc(imapSession).build()) {
            InetSocketAddress address = (InetSocketAddress) ctx.channel().remoteAddress();
            LOGGER.info("Connection closed for {} and user {}", address.getAddress().getHostAddress(), retrieveUsername(imapSession));

            closeSaslExchange(imapSession);
            Optional.ofNullable(imapSession).ifPresent(ImapSession::cancelOngoingProcessing);
            discardPendingRequests(ctx);
            Optional.ofNullable(imapSession)
                .map(ImapSession::logout)
                .orElse(Mono.empty())
                .doFinally(Throwing.consumer(signal -> {
                    imapConnectionsMetric.decrement();
                    super.channelInactive(ctx);
                }))
                .subscribe(any -> {

                }, ctx::fireExceptionCaught);
        }
    }

    static String retrieveUsername(ImapSession imapSession) {
        return Optional.ofNullable(imapSession)
            .flatMap(session -> Optional.ofNullable(session.getUserName()))
            .map(Username::asString)
            .orElse("");
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        ImapSession imapSession = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).getAndSet(null);
        String username = retrieveUsername(imapSession);
        try (Closeable closeable = mdc(imapSession).build()) {
            closeSaslExchange(imapSession);
            if (cause instanceof SocketException) {
                logExpectedException("Socket exception encountered for user " + username, cause);
            } else if (isSslHandshkeException(cause)) {
                logExpectedException("SSL handshake rejected", cause);
            } else if (isNotSslRecordException(cause)) {
                logExpectedException("Not an SSL record", cause);
            } else if (isSslException(cause)) {
                logExpectedException("SSL error", cause);
            } else if (cause instanceof ConnectionCheck.ConnectionRejectedException) {
                logExpectedException("Connection rejected", cause);
            } else if (!(cause instanceof ClosedChannelException)) {
                LOGGER.error("Error while processing imap request", cause);
            }

            if (cause instanceof TooLongFrameException) {

                // Max line length exceeded
                // See RFC 2683 section 3.2.1
                //
                // "For its part, a server should allow for a command line of at
                // least
                // 8000 octets. This provides plenty of leeway for accepting
                // reasonable
                // length commands from clients. The server should send a BAD
                // response
                // to a command that does not end within the server's maximum
                // accepted
                // command length."
                //
                // See also JAMES-1190
                ChannelImapResponseWriter writer = new ChannelImapResponseWriter(ctx.channel(), imapSession);
                ImapResponseComposerImpl response = new ImapResponseComposerImpl(writer);
                response.untaggedResponse(ImapConstants.BAD + " failed. Maximum command line length exceeded");
                response.flush();

            } else if (cause instanceof ReactiveThrottler.RejectedException) {
                manageRejectedException(ctx, (ReactiveThrottler.RejectedException) cause);
            } else {
                manageUnknownError(ctx);
            }
        }
    }

    private void closeSaslExchange(ImapSession imapSession) {
        try {
            // Fallback when the connection terminates or encounters an unexpected transport exception during a pending exchange.
            Optional.ofNullable(imapSession).ifPresent(ImapSaslExchangeTracker::closeForSession);
        } catch (RuntimeException e) {
            LOGGER.warn("Failed to close the active IMAP SASL exchange", e);
        }
    }

    private void logExpectedException(String message, Throwable cause) {
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug(message, cause);
        } else {
            LOGGER.info("{}: {}", message, cause.getMessage());
        }
    }

    private boolean isSslHandshkeException(Throwable cause) {
        return cause instanceof DecoderException
            && cause.getCause() instanceof SSLHandshakeException;
    }

    private boolean isNotSslRecordException(Throwable cause) {
        return cause instanceof DecoderException &&
            cause.getCause() instanceof NotSslRecordException;
    }

    private boolean isSslException(Throwable cause) {
        return cause instanceof DecoderException
            && cause.getCause() instanceof SSLException;
    }

    private void manageRejectedException(ChannelHandlerContext ctx, ReactiveThrottler.RejectedException cause) throws IOException {
        if (cause.getImapMessage() instanceof AbstractImapRequest) {
            ImapSession imapSession = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();
            AbstractImapRequest req = (AbstractImapRequest) cause.getImapMessage();
            ChannelImapResponseWriter writer = new ChannelImapResponseWriter(ctx.channel(), imapSession);
            ImapResponseComposerImpl response = new ImapResponseComposerImpl(writer);
            new ResponseEncoder(encoder, response)
                .respond(new ImmutableStatusResponse(StatusResponse.Type.NO, req.getTag(), req.getCommand(),
                    new HumanReadableText(cause.getClass().getName(), cause.getMessage()), null));
            response.flush();
        } else {
            manageUnknownError(ctx);
        }
    }

    private void manageUnknownError(ChannelHandlerContext ctx) {
        // logout on error not sure if that is the best way to handle it
        ImapSession imapSession = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();
        Optional.ofNullable(imapSession).ifPresent(ImapSession::cancelOngoingProcessing);

        Optional.ofNullable(imapSession)
            .map(ImapSession::logout)
            .orElse(Mono.empty())
            .doFinally(Throwing.consumer(signal -> {
                // Make sure we close the channel after all the buffers were flushed out
                Channel channel = ctx.channel();
                if (channel.isActive()) {
                    channel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
                }
                super.channelInactive(ctx);
            }))
            .subscribe(any -> {

            }, e -> {
                LOGGER.error("Exception while handling errors for channel {} and user {}", ctx.channel(),
                    Optional.ofNullable(imapSession).map(u -> u.getUserName().asString()).orElse(""), e);
                Channel channel = ctx.channel();
                if (channel.isActive()) {
                    channel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
                }
            });
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        channelRead(ctx, msg, false);
    }

    /**
     * @param handedOver true when the request was queued and the request that completed before it handed it
     *                   its execution slot: it runs right away, ahead of the requests read meanwhile.
     */
    private void channelRead(ChannelHandlerContext ctx, Object msg, boolean handedOver) {
        imapCommandsMetric.increment();
        ImapSession session = ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get();
        Attribute<Disposable> disposableAttribute = ctx.channel().attr(REQUEST_IN_FLIGHT_ATTRIBUTE_KEY);
        Optional.ofNullable(ctx.channel().attr(REQUEST_COUNTER))
            .flatMap(counter -> Optional.ofNullable(counter.get()))
            .ifPresent(AtomicLong::incrementAndGet);

        ImapLinerarizer linearalizer = ctx.channel().attr(LINEARIZER_ATTRIBUTE_KEY).get();
        synchronized (linearalizer) {
            if (linearalizer.closing.get()) {
                // The connection is being closed for too many pipelined requests
                closeQuietly(msg);
                return;
            }
            if (!handedOver && linearalizer.isExecutingRequest.get()) {
                int queued = linearalizer.enqueue(msg);
                if (queued >= maxPipelinedRequestsBeforeClosing) {
                    closeUponTooManyQueuedRequests(ctx, linearalizer);
                } else if (queued >= maxPipelinedRequests && linearalizer.readSuspended.compareAndSet(false, true)) {
                    // Stop reading the socket until the queued requests are processed
                    ctx.channel().config().setAutoRead(false);
                }
                return;
            }
            linearalizer.isExecutingRequest.set(true);
        }

        ChannelImapResponseWriter writer = new ChannelImapResponseWriter(ctx.channel(), session);
        ImapResponseComposerImpl response = new ImapResponseComposerImpl(writer)
            .setUtf8Accepted(session.utf8Enabled());
        writer.setFlushCallback(response::flush);
        ImapMessage message = (ImapMessage) msg;
        clearRefusedStartTls(ctx, session, message);

        beforeIDLEUponProcessing(ctx);
        // Compress the responses of this command against each other, until its tagged response is written
        DeflateEncoder.startResponse(ctx.channel());
        ResponseEncoder responseEncoder = new ResponseEncoder(encoder, response);
        Disposable disposable = reactiveThrottler.throttle(processor.processReactive(message, responseEncoder, session)
                .doOnEach(Throwing.consumer(signal -> {
                    if (session.getState() == ImapSessionState.LOGOUT) {
                        // Make sure we close the channel after all the buffers were flushed out
                        // Write the pending responses (eg the BYE of a third authentication failure) before closing
                        flushOnEventLoop(ctx, response);
                        Channel channel = ctx.channel();
                        if (channel.isActive()) {
                            channel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
                        }
                    }
                    if (signal.isOnComplete()) {
                        IOException failure = responseEncoder.getFailure();
                        if (failure != null) {
                            try (Closeable mdc = ReactorUtils.retrieveMDCBuilder(signal).build()) {
                                LOGGER.info(failure.getMessage());
                                LOGGER.debug("Failed to write {}", message, failure);
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }

                            ctx.fireExceptionCaught(failure);
                        }
                    }
                    if (signal.isOnComplete() || signal.isOnError()) {
                        // Clean up before the responses are written: the client answers them right away (eg a refused
                        // COMPRESS must no longer hold back its next command). And before releasing the slot: the next
                        // request can start right after, its heartbeat must not be removed by this cleanup
                        afterIDLEUponProcessing(ctx);
                        endRefusedCompress(ctx, session, message);
                    }
                    // Write the responses before releasing the slot: a request read once it is released runs right
                    // away on the event loop, its responses would otherwise overtake these ones (RFC 9051 section 5.5).
                    // Outside of the lock: the event loop may wait for it in channelRead
                    flushOnEventLoop(ctx, response, signal.isOnComplete() || signal.isOnError());
                    Object waitingMessage;
                    synchronized (linearalizer) {
                        // Before releasing the slot: the in-flight handle of the next request must not be removed
                        disposableAttribute.set(null);
                        waitingMessage = linearalizer.poll();
                        // RFC 9051 section 5.5: keep the slot for the next queued request, so that a request read
                        // before it runs does not overtake it
                        linearalizer.isExecutingRequest.set(waitingMessage != null && signal.isOnComplete());
                    }
                    if (signal.hasError()) {
                        ctx.fireExceptionCaught(signal.getThrowable());
                    }
                    resumeReadingIfDrained(ctx, linearalizer);
                    ctx.fireChannelReadComplete();
                    if (waitingMessage != null) {
                        if (signal.isOnComplete()) {
                            ctx.channel().eventLoop().execute(
                                () -> channelRead(ctx, waitingMessage, true));
                        } else {
                            // The pipeline stops on the failed command: this one and the ones
                            // behind it are never going to run, release what they hold.
                            ImapRequestFrameDecoder.endInputHold(ctx.channel(), waitingMessage);
                            closeQuietly(waitingMessage);
                            discardPendingRequests(ctx);
                        }
                    }
                }))
                .contextWrite(ReactorUtils.context("imap", mdc(session))), message,
                runnable -> ctx.channel().eventLoop().execute(runnable))
            // Manage throttling errors
            .doOnError(e -> endRefusedCompress(ctx, session, message))
            .doOnError(e -> DeflateEncoder.endResponse(ctx.channel()))
            // A cancelled request writes no tagged response: give the compressor back
            .doOnCancel(() -> DeflateEncoder.endResponse(ctx.channel()))
            .doOnError(ctx::fireExceptionCaught)
            .doFinally(Throwing.consumer(any -> {
                endRefusedCompress(ctx, session, message);
                ImapRequestFrameDecoder.endInputHold(ctx.channel(), message);
                if (message instanceof Closeable) {
                    ((Closeable) message).close();
                }
            }))
            .subscribe();
        disposableAttribute.set(disposable);
    }

    private void clearRefusedStartTls(ChannelHandlerContext ctx, ImapSession session, ImapMessage message) {
        // StartTLSProcessor refuses STARTTLS when it is not supported: the session goes on unencrypted, and
        // the commands following the refused STARTTLS must be processed.
        if (message instanceof StartTLSRequest && !session.supportStartTLS()) {
            AllButStartTlsLineBasedChannelHandler.clearStartTlsInFlight(ctx.channel());
        }
    }

    /**
     * A COMPRESS that ended without starting compression (refused, rejected by the throttler, failed or cancelled):
     * the session goes on uncompressed. Done before its answer is flushed, so that the next command of the client is
     * read. When compression starts, the installation of the inflater ends the COMPRESS in flight instead.
     */
    private void endRefusedCompress(ChannelHandlerContext ctx, ImapSession session, ImapMessage message) {
        if (!(message instanceof CompressRequest)
            || (session instanceof NettyImapSession nettyImapSession && nettyImapSession.isCompressionStarting())) {
            return;
        }
        Channel channel = ctx.channel();
        if (channel.eventLoop().inEventLoop()) {
            ImapRequestFrameDecoder.endCompressInFlight(channel);
        } else {
            channel.eventLoop().execute(() -> ImapRequestFrameDecoder.endCompressInFlight(channel));
        }
    }

    private void beforeIDLEUponProcessing(ChannelHandlerContext ctx) {
        if (!ignoreIDLEUponProcessing) {
            try {
                ctx.pipeline().addBefore(NettyConstants.CORE_HANDLER, NettyConstants.HEARTBEAT_HANDLER, heartbeatHandler);
            } catch (IllegalArgumentException e) {
                LOGGER.info("heartbeat handler is already part of this pipeline", e);
            }
        }
    }

    private void afterIDLEUponProcessing(ChannelHandlerContext ctx) {
        if (!ignoreIDLEUponProcessing) {
            try {
                ctx.pipeline().remove(NettyConstants.HEARTBEAT_HANDLER);
            } catch (NoSuchElementException e) {
                LOGGER.info("Heartbeat handler was concurrently removed");
            }
        }
    }
}
