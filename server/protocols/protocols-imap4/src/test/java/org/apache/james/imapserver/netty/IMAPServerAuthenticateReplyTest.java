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

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.Socket;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.james.imap.api.ConnectionCheck;
import org.apache.james.imap.api.ImapConfiguration;
import org.apache.james.imap.api.ImapMessage;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.process.ImapProcessor;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.encode.ImapEncoder;
import org.apache.james.imap.encode.ImapResponseComposer;
import org.apache.james.imap.encode.main.DefaultImapEncoderFactory;
import org.apache.james.imap.main.DefaultImapDecoderFactory;
import org.apache.james.imap.message.request.AuthenticateRequest;
import org.apache.james.metrics.api.NoopGaugeRegistry;
import org.apache.james.protocols.api.sasl.SaslAuthenticator;
import org.apache.james.protocols.api.sasl.SaslExchange;
import org.apache.james.protocols.api.sasl.SaslIdentity;
import org.apache.james.protocols.api.sasl.SaslInitialRequest;
import org.apache.james.protocols.api.sasl.SaslMechanism;
import org.apache.james.protocols.api.sasl.SaslStep;
import org.apache.james.protocols.netty.AbstractChannelPipelineFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.github.fge.lambdas.Throwing;
import com.google.common.collect.ImmutableList;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import reactor.core.publisher.Mono;

/**
 * The end of the first step of AUTHENTICATE and the answer to the line of the client write in the same response
 * composer. Forces the first one to happen while the second one is being composed.
 */
class IMAPServerAuthenticateReplyTest extends AbstractIMAPServerTest {
    // Reached only when the steps do not overlap, as expected
    private static final long NO_OVERLAP_TIMEOUT_MS = 500;

    private static class SuccessDataSaslMechanism implements SaslMechanism {
        @Override
        public String name() {
            return "SUCCESSDATA";
        }

        @Override
        public SaslExchange start(SaslInitialRequest request, SaslAuthenticator authenticator) {
            return new SaslExchange() {
                @Override
                public SaslStep firstStep() {
                    return new SaslStep.Success(new SaslIdentity(USER, USER), Optional.of("data".getBytes(US_ASCII)));
                }

                @Override
                public SaslStep onResponse(byte[] clientResponse) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void close() {
                }
            };
        }
    }

    private final CountDownLatch replyStarted = new CountDownLatch(1);
    private final CountDownLatch partialReplyWritten = new CountDownLatch(1);
    private final CountDownLatch replyComposed = new CountDownLatch(1);

    private IMAPServer imapServer;

    @AfterEach
    void tearDown() {
        if (imapServer != null) {
            imapServer.destroy();
        }
    }

    @Test
    void replyShouldBeWrittenOnceWhenTheFirstStepEndsMeanwhile() throws Exception {
        imapServer = createImapServer("imapServer.xml");

        assertThat(authenticate("PLAIN", Base64.getEncoder().encodeToString(("\0" + USER.asString() + "\0" + USER_PASS).getBytes(US_ASCII))))
            .isEqualTo("AAAA OK AUTHENTICATE completed.");
    }

    @Test
    void replyToASuccessDataAcknowledgementShouldBeWrittenOnceWhenTheFirstStepEndsMeanwhile() throws Exception {
        imapServer = createImapServer("imapServer.xml", ImmutableList.of(new SuccessDataSaslMechanism()));

        assertThat(authenticate("SUCCESSDATA", ""))
            .isEqualTo("AAAA OK AUTHENTICATE completed.");
    }

    private String authenticate(String mechanism, String response) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", imapServer.getListenAddresses().get(0).getPort())) {
            socket.setSoTimeout(10_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
            OutputStream output = socket.getOutputStream();
            reader.readLine();

            output.write(("AAAA AUTHENTICATE " + mechanism + "\r\n").getBytes(US_ASCII));
            output.flush();
            assertThat(reader.readLine()).startsWith("+");
            output.write((response + "\r\n").getBytes(US_ASCII));
            output.flush();
            return reader.readLine();
        }
    }

    @Override
    protected IMAPServer instantiateImapServer(ImapProcessor processor, Set<ConnectionCheck> connectionChecks) {
        return new IMAPServer(
            new DefaultImapDecoderFactory().buildImapDecoder(),
            holdStartedReply(new DefaultImapEncoderFactory().buildImapEncoder()),
            holdEndOfFirstStep(processor),
            new ImapMetrics(metricFactory),
            new NoopGaugeRegistry(), connectionChecks) {

            @Override
            protected AbstractChannelPipelineFactory createPipelineFactory() {
                AbstractChannelPipelineFactory<?> pipelineFactory = super.createPipelineFactory();
                return new AbstractChannelPipelineFactory(getFrameHandlerFactory(), getExecutorGroup()) {
                    @Override
                    protected ChannelInboundHandlerAdapter createHandler() {
                        return createCoreHandler();
                    }

                    @Override
                    public void initChannel(Channel channel) {
                        channel.pipeline().addLast(pipelineFactory);
                        channel.pipeline().addLast(holdPartialWrite());
                    }
                };
            }
        };
    }

    private ImapProcessor holdEndOfFirstStep(ImapProcessor processor) {
        return new ImapProcessor() {
            @Override
            public Mono<Void> processReactive(ImapMessage message, Responder responder, ImapSession session) {
                Mono<Void> processing = processor.processReactive(message, responder, session);
                if (message instanceof AuthenticateRequest) {
                    return processing.then(Mono.fromRunnable(Throwing.runnable(() -> replyStarted.await(10, TimeUnit.SECONDS))));
                }
                return processing;
            }

            @Override
            public void configure(ImapConfiguration imapConfiguration) {
                processor.configure(imapConfiguration);
            }
        };
    }

    private ImapEncoder holdStartedReply(ImapEncoder encoder) {
        return (message, composer) -> {
            if (message instanceof StatusResponse) {
                encoder.encode(message, holdOnceTagged(composer));
                replyComposed.countDown();
            } else {
                encoder.encode(message, composer);
            }
        };
    }

    private ImapResponseComposer holdOnceTagged(ImapResponseComposer composer) {
        return (ImapResponseComposer) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ImapResponseComposer.class},
            (proxy, method, args) -> {
                Object result = method.invoke(composer, args);
                if (method.getName().equals("tag")) {
                    replyStarted.countDown();
                    partialReplyWritten.await(NO_OVERLAP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                }
                return result;
            });
    }

    /**
     * A write that does not end with a line end holds a part of a response only.
     */
    private ChannelOutboundHandlerAdapter holdPartialWrite() {
        return new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                if (msg instanceof ByteBuf buffer && buffer.isReadable() && buffer.getByte(buffer.writerIndex() - 1) != '\n') {
                    partialReplyWritten.countDown();
                    replyComposed.await(10, TimeUnit.SECONDS);
                }
                super.write(ctx, msg, promise);
            }
        };
    }
}
