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
package org.apache.james.protocols.netty;

import static org.apache.james.protocols.api.ProtocolSession.State.Connection;

import java.io.Closeable;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.channels.ClosedChannelException;
import java.time.Clock;
import java.time.Instant;
import java.util.Deque;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.Predicate;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

import org.apache.james.protocols.api.CommandDetectionSession;
import org.apache.james.protocols.api.Protocol;
import org.apache.james.protocols.api.ProtocolSession;
import org.apache.james.protocols.api.ProtocolSessionImpl;
import org.apache.james.protocols.api.ProtocolTransport;
import org.apache.james.protocols.api.ProxyInformation;
import org.apache.james.protocols.api.Response;
import org.apache.james.protocols.api.StartTlsResponse;
import org.apache.james.protocols.api.handler.ClientAddressConnectHandler;
import org.apache.james.protocols.api.handler.ConnectHandler;
import org.apache.james.protocols.api.handler.DisconnectHandler;
import org.apache.james.protocols.api.handler.LineHandler;
import org.apache.james.protocols.api.handler.ProtocolHandlerChain;
import org.apache.james.protocols.api.handler.ProtocolHandlerResultHandler;
import org.apache.james.util.MDCBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.handler.codec.haproxy.HAProxyProxiedProtocol;
import io.netty.handler.ssl.NotSslRecordException;
import io.netty.util.AttributeKey;

/**
 * {@link ChannelInboundHandlerAdapter} which is used by the SMTPServer and other line based protocols
 */
public class BasicChannelInboundHandler extends ChannelInboundHandlerAdapter implements LineHandlerAware {
    private static final Logger LOGGER = LoggerFactory.getLogger(BasicChannelInboundHandler.class);
    public static final AttributeKey<Instant> CONNECTION_DATE = AttributeKey.newInstance("smtpConnectionDate");
    public static final ProtocolSession.AttachmentKey<MDCBuilder> MDC_ATTRIBUTE_KEY = ProtocolSession.AttachmentKey.of("bound_MDC", MDCBuilder.class);
    public static final AttributeKey<CommandDetectionSession> SESSION_ATTRIBUTE_KEY =
            AttributeKey.valueOf("session");

    protected final Protocol protocol;
    protected final ProtocolHandlerChain chain;
    protected final Encryption secure;
    protected final boolean proxyRequired;
    private final ProtocolMDCContextFactory mdcContextFactory;
    private final Deque<ChannelInboundHandlerAdapter> behaviourOverrides = new ConcurrentLinkedDeque<>();
    private final Optional<LineHandler> lineHandler;
    protected final LinkedList<ProtocolHandlerResultHandler> resultHandlers;

    public BasicChannelInboundHandler(ProtocolMDCContextFactory mdcContextFactory, Protocol protocol) {
        this(mdcContextFactory, protocol, null, false);
    }

    public BasicChannelInboundHandler(ProtocolMDCContextFactory mdcContextFactory, Protocol protocol, Encryption secure, boolean proxyRequired) {
        this.mdcContextFactory = mdcContextFactory;
        this.protocol = protocol;
        this.chain = protocol.getProtocolChain();
        this.secure = secure;
        this.proxyRequired = proxyRequired;
        this.lineHandler = chain.getFirstHandler(LineHandler.class);
        this.resultHandlers = chain.getHandlers(ProtocolHandlerResultHandler.class);
    }


    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        MDCBuilder boundMDC = mdcContextFactory.onBound(protocol, ctx);
        ctx.channel().attr(CONNECTION_DATE).set(Clock.systemUTC().instant());
        try (Closeable closeable = boundMDC.build()) {
            ProtocolSession session = createSession(ctx);
            session.setAttachment(MDC_ATTRIBUTE_KEY, boundMDC, Connection);
            ctx.channel().attr(SESSION_ATTRIBUTE_KEY).set(session);

            LOGGER.info("Connection established from {}", session.getRemoteAddress().getAddress().getHostAddress());
            if (!proxyRequired) {
                onClientAddressKnown(session);
            }
            // Behind the PROXY protocol, the handlers needing the client address run once the PROXY header is read.
            // This handler runs on its own executor: the PROXY handler, on the IO thread, may already have decoded
            // the header and left the pipeline, hence the configuration, and not the pipeline, decides.
            runConnectHandlers(session, handler -> !(proxyRequired && handler instanceof ClientAddressConnectHandler));

            super.channelActive(ctx);
        }
    }

    /**
     * Called once per connection, before the connect handlers, as soon as {@link ProtocolSession#getRemoteAddress()}
     * is the address of the client: upon connection, or once the PROXY header is read behind the PROXY protocol.
     *
     * Runs on the executor of the session: it must not block.
     */
    protected void onClientAddressKnown(ProtocolSession session) {

    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private void runConnectHandlers(ProtocolSession session, Predicate<ConnectHandler> filter) {
        List<ConnectHandler> connectHandlers = chain.getHandlers(ConnectHandler.class);
        List<ProtocolHandlerResultHandler> resultHandlers = chain.getHandlers(ProtocolHandlerResultHandler.class);

        for (ConnectHandler cHandler : connectHandlers) {
            if (!filter.test(cHandler)) {
                continue;
            }
            long start = System.currentTimeMillis();
            Response response = cHandler.onConnect(session);
            long executionTime = System.currentTimeMillis() - start;

            for (ProtocolHandlerResultHandler resultHandler : resultHandlers) {
                resultHandler.onResponse(session, response, executionTime, cHandler);
            }
            if (response != null) {
                // TODO: This kind of sucks but I was able to come up with something more elegant here
                ((ProtocolSessionImpl) session).getProtocolTransport().writeResponse(response, session);
            }
        }
    }

    private MDCBuilder mdc(ChannelHandlerContext ctx) {
        ProtocolSession session = (ProtocolSession) ctx.channel().attr(SESSION_ATTRIBUTE_KEY).get();

        return Optional.ofNullable(session)
            .flatMap(s -> s.getAttachment(MDC_ATTRIBUTE_KEY, Connection))
            .map(mdc -> mdcContextFactory.withContext(session)
                .addToContext(mdc))
            .orElseGet(MDCBuilder::create);
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        try (Closeable closeable = mdc(ctx).build()) {
            List<DisconnectHandler> connectHandlers = chain.getHandlers(DisconnectHandler.class);
            ProtocolSession session = (ProtocolSession) ctx.channel().attr(SESSION_ATTRIBUTE_KEY).get();
            if (connectHandlers != null) {
                for (DisconnectHandler connectHandler : connectHandlers) {
                    connectHandler.onDisconnect(session);
                }
            }
            LOGGER.info("Connection closed for {}", ctx.channel().remoteAddress());
            cleanup(ctx);
            super.channelInactive(ctx);
        }
    }


    private static String retrieveIp(ChannelHandlerContext ctx) {
        SocketAddress remoteAddress = ctx.channel().remoteAddress();
        if (remoteAddress instanceof InetSocketAddress) {
            InetSocketAddress address = (InetSocketAddress) remoteAddress;
            return address.getAddress().getHostAddress();
        }
        return remoteAddress.toString();
    }

    /**
     * Call the {@link LineHandler} 
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg instanceof HAProxyMessage) {
            handleHAProxyMessage(ctx, (HAProxyMessage) msg);
            return;
        }
        ChannelInboundHandlerAdapter override = behaviourOverrides.peekFirst();
        if (override != null) {
            try (Closeable closeable = mdc(ctx).build()) {
                override.channelRead(ctx, msg);
            }
            return;
        }

        try (Closeable closeable = mdc(ctx).build()) {
            ProtocolSession pSession = (ProtocolSession) ctx.channel().attr(SESSION_ATTRIBUTE_KEY).get();

            if (lineHandler.isPresent()) {
                ByteBuf buf = (ByteBuf) msg;
                byte[] bytes = new byte[buf.readableBytes()];
                buf.getBytes(0, bytes);
                LineHandler lHandler = lineHandler.get();
                long start = System.currentTimeMillis();
                Response response = lHandler.onLine(pSession, bytes);
                long executionTime = System.currentTimeMillis() - start;

                for (ProtocolHandlerResultHandler resultHandler : resultHandlers) {
                    response = resultHandler.onResponse(pSession, response, executionTime, lHandler);
                }
                if (response != null) {
                    // TODO: This kind of sucks but I was able to come up with something more elegant here
                    ((ProtocolSessionImpl) pSession).getProtocolTransport().writeResponse(response, pSession);
                }
                if (!(response instanceof StartTlsResponse)) {
                    // The line was processed without starting TLS: a refused STARTTLS must not block the next commands
                    AllButStartTlsLineBasedChannelHandler.clearStartTlsInFlight(ctx.channel());
                }
            }

            super.channelReadComplete(ctx);
        } finally {
            ((ByteBuf) msg).release();
        }
    }

    private void handleHAProxyMessage(ChannelHandlerContext ctx, HAProxyMessage haproxyMsg) throws Exception {
        try {
            ProtocolSession pSession = (ProtocolSession) ctx.channel().attr(SESSION_ATTRIBUTE_KEY).get();
            if (haproxyMsg.proxiedProtocol().equals(HAProxyProxiedProtocol.TCP4) || haproxyMsg.proxiedProtocol().equals(HAProxyProxiedProtocol.TCP6)) {

                ProxyInformation proxyInformation = new ProxyInformation(
                    new InetSocketAddress(haproxyMsg.sourceAddress(), haproxyMsg.sourcePort()),
                    new InetSocketAddress(haproxyMsg.destinationAddress(), haproxyMsg.destinationPort()));
                LOGGER.info("Connection from {} runs through {} proxy", haproxyMsg.sourceAddress(), haproxyMsg.destinationAddress());

                if (pSession != null) {
                    pSession.setProxyInformation(proxyInformation);

                    // Refresh MDC info to account for proxying
                    MDCBuilder boundMDC = mdcContextFactory.onBound(protocol, ctx);
                    boundMDC.addToContext("proxy.source", proxyInformation.getSource().toString());
                    boundMDC.addToContext("proxy.destination", proxyInformation.getDestination().toString());
                    boundMDC.addToContext("proxy.ip", retrieveIp(ctx));
                    pSession.setAttachment(MDC_ATTRIBUTE_KEY, boundMDC, Connection);

                    try (Closeable closeable = mdc(ctx).build()) {
                        onClientAddressKnown(pSession);
                        runConnectHandlers(pSession, ClientAddressConnectHandler.class::isInstance);
                    }
                }
            } else {
                throw new IllegalArgumentException("Only TCP4/TCP6 are supported when using PROXY protocol.");
            }

            super.channelReadComplete(ctx);
        } finally {
            haproxyMsg.release();
        }
    }


    /**
     * Cleanup the channel
     */
    protected void cleanup(ChannelHandlerContext ctx) {
        ProtocolSession session = (ProtocolSession) ctx.channel().attr(SESSION_ATTRIBUTE_KEY).getAndSet(null);
        if (session != null) {
            session.resetState();
        }
        ctx.close();
    }

    
    
    protected ProtocolSession createSession(ChannelHandlerContext ctx) {
        return protocol.newSession(new NettyProtocolTransport(ctx.channel(), secure, proxyRequired));
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        try (Closeable closeable = mdc(ctx).build()) {
            Channel channel = ctx.channel();
            ProtocolSession session = (ProtocolSession) ctx.channel().attr(SESSION_ATTRIBUTE_KEY).get();
            if (cause instanceof TooLongFrameException && session != null) {
                Response r = session.newLineTooLongResponse();
                ProtocolTransport transport = ((ProtocolSessionImpl) session).getProtocolTransport();
                if (r != null) {
                    transport.writeResponse(r, session);
                }
            } else {
                if (channel.isActive() && session != null) {
                    ProtocolTransport transport = ((ProtocolSessionImpl) session).getProtocolTransport();

                    Response r = session.newFatalErrorResponse();
                    if (r != null) {
                        transport.writeResponse(r, session);
                    }
                    transport.writeResponse(Response.DISCONNECT, session);
                }
                if (cause instanceof SocketException) {
                    logExpectedException("Socket exception encountered", cause);
                } else if (isSslHandshkeException(cause)) {
                    logExpectedException("SSL handshake rejected", cause);
                } else if (isNotSslRecordException(cause)) {
                    logExpectedException("Not an SSL record", cause);
                } else if (isSslException(cause)) {
                    logExpectedException("Encountered SSL exception", cause);
                } else if (!(cause instanceof ClosedChannelException)) {
                    LOGGER.error("Unable to process request", cause);
                }
                ctx.close();
            }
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
        return cause instanceof DecoderException &&
            cause.getCause() instanceof SSLHandshakeException;
    }

    private boolean isNotSslRecordException(Throwable cause) {
        return cause instanceof DecoderException &&
            cause.getCause() instanceof NotSslRecordException;
    }

    private boolean isSslException(Throwable cause) {
        return cause instanceof DecoderException &&
            cause.getCause() instanceof SSLException;
    }

    @Override
    public void pushLineHandler(ChannelInboundHandlerAdapter lineHandlerUpstreamHandler) {
        behaviourOverrides.addFirst(lineHandlerUpstreamHandler);
    }

    @Override
    public void popLineHandler() {
        if (!behaviourOverrides.isEmpty()) {
            behaviourOverrides.removeFirst();
        }
    }

}
