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

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.james.imap.api.ImapConfiguration;
import org.apache.james.imap.api.ImapMessage;
import org.apache.james.imap.api.Tag;
import org.apache.james.imap.api.message.response.ImapResponseMessage;
import org.apache.james.imap.api.process.ImapProcessor;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.message.Literal;
import org.apache.james.imap.message.request.CompressRequest;
import org.apache.james.metrics.api.NoopGaugeRegistry;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableSet;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class ImapChannelUpstreamHandlerTest {
    private static final ImapMessage FAILING_COMMAND = new ImapMessage() { };
    private static final ImapMessage LONG_COMMAND = new ImapMessage() { };

    @Test
    void cleanupOfACompletedRequestShouldNotClearTheInFlightHandleOfTheNextOne() {
        Sinks.One<Void> failingCommandResult = Sinks.one();
        ImapProcessor processor = new ImapProcessor() {
            @Override
            public Mono<Void> processReactive(ImapMessage message, Responder responder, ImapSession session) {
                if (message == FAILING_COMMAND) {
                    return failingCommandResult.asMono();
                }
                return Mono.never();
            }

            @Override
            public void configure(ImapConfiguration imapConfiguration) {
            }
        };
        ImapChannelUpstreamHandler handler = ImapChannelUpstreamHandler.builder()
            .hello("* OK test")
            .processor(processor)
            .encoder((message, composer) -> { })
            .compress(false)
            .imapMetrics(new ImapMetrics(new RecordingMetricFactory()))
            .ignoreIDLEUponProcessing(false)
            .heartbeatInterval(Duration.ZERO)
            .reactiveThrottler(new ReactiveThrottler(new NoopGaugeRegistry(), -1, 0))
            .connectionChecks(ImmutableSet.of())
            .proxyRequired(false)
            .imapChannelGroup(new DefaultChannelGroup(GlobalEventExecutor.INSTANCE))
            .build();
        // The failure of the first request is propagated once its slot is released: the next request is read then
        AtomicBoolean nextRequestRead = new AtomicBoolean(false);
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
                ch.pipeline().addLast(NettyConstants.CORE_HANDLER, handler);
                ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                    @Override
                    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                        if (!nextRequestRead.getAndSet(true)) {
                            ctx.pipeline().fireChannelRead(LONG_COMMAND);
                        }
                    }
                });
            }
        }) {
            @Override
            protected SocketAddress remoteAddress0() {
                return new InetSocketAddress("10.1.2.3", 40000);
            }
        };
        channel.runPendingTasks();

        channel.pipeline().fireChannelRead(FAILING_COMMAND);
        failingCommandResult.tryEmitError(new RuntimeException("failing command"));
        channel.runPendingTasks();

        assertThat(nextRequestRead).isTrue();
        assertThat(channel.attr(NettyConstants.REQUEST_IN_FLIGHT_ATTRIBUTE_KEY).get())
            .as("the long command can still be cancelled")
            .isNotNull();
        assertThat(channel.pipeline().get(NettyConstants.HEARTBEAT_HANDLER))
            .as("the long command has its heartbeat")
            .isNotNull();
    }

    @Test
    void compressRejectedByTheThrottlerShouldNotBlockTheNextCommands() {
        ImapProcessor processor = new ImapProcessor() {
            @Override
            public Mono<Void> processReactive(ImapMessage message, Responder responder, ImapSession session) {
                return Mono.never();
            }

            @Override
            public void configure(ImapConfiguration imapConfiguration) {
            }
        };
        ImapChannelUpstreamHandler handler = ImapChannelUpstreamHandler.builder()
            .hello("* OK test")
            .processor(processor)
            .encoder((message, composer) -> { })
            .compress(true)
            .imapMetrics(new ImapMetrics(new RecordingMetricFactory()))
            .ignoreIDLEUponProcessing(true)
            .heartbeatInterval(Duration.ZERO)
            .reactiveThrottler(new ReactiveThrottler(new NoopGaugeRegistry(), 1, 0))
            .connectionChecks(ImmutableSet.of())
            .proxyRequired(false)
            .imapChannelGroup(new DefaultChannelGroup(GlobalEventExecutor.INSTANCE))
            .build();
        EmbeddedChannel busyChannel = channelWith(handler);
        EmbeddedChannel compressChannel = channelWith(handler);
        // The only request slot of the server is taken
        busyChannel.pipeline().fireChannelRead(LONG_COMMAND);
        busyChannel.runPendingTasks();

        compressChannel.attr(NettyConstants.COMPRESS_IN_FLIGHT_ATTRIBUTE_KEY).set(true);
        compressChannel.pipeline().fireChannelRead(new CompressRequest(new Tag("c"), "DEFLATE"));
        compressChannel.runPendingTasks();

        assertThat(ImapRequestFrameDecoder.isCompressInFlight(compressChannel)).isFalse();
    }

    @Test
    void theAnswerOfARefusedCompressShouldBeWrittenOnceItsNextCommandCanBeRead() {
        // The client sends its next command upon the answer: it must not be taken for data pipelined after COMPRESS
        ImapProcessor processor = new ImapProcessor() {
            @Override
            public Mono<Void> processReactive(ImapMessage message, Responder responder, ImapSession session) {
                return Mono.fromRunnable(() -> responder.respond(new ImapResponseMessage() { }));
            }

            @Override
            public void configure(ImapConfiguration imapConfiguration) {
            }
        };
        ImapChannelUpstreamHandler handler = ImapChannelUpstreamHandler.builder()
            .hello("* OK test")
            .processor(processor)
            .encoder((message, composer) -> composer.untagged().message("NO").end())
            .compress(true)
            .imapMetrics(new ImapMetrics(new RecordingMetricFactory()))
            .ignoreIDLEUponProcessing(true)
            .heartbeatInterval(Duration.ZERO)
            .reactiveThrottler(new ReactiveThrottler(new NoopGaugeRegistry(), -1, 0))
            .connectionChecks(ImmutableSet.of())
            .proxyRequired(false)
            .imapChannelGroup(new DefaultChannelGroup(GlobalEventExecutor.INSTANCE))
            .build();
        List<Boolean> compressInFlightUponWrites = new CopyOnWriteArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
                ch.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        compressInFlightUponWrites.add(ImapRequestFrameDecoder.isCompressInFlight(ctx.channel()));
                        super.write(ctx, msg, promise);
                    }
                });
                ch.pipeline().addLast(NettyConstants.CORE_HANDLER, handler);
            }
        }) {
            @Override
            protected SocketAddress remoteAddress0() {
                return new InetSocketAddress("10.1.2.3", 40000);
            }
        };
        channel.runPendingTasks();
        compressInFlightUponWrites.clear();

        channel.attr(NettyConstants.COMPRESS_IN_FLIGHT_ATTRIBUTE_KEY).set(true);
        channel.pipeline().fireChannelRead(new CompressRequest(new Tag("c"), "DEFLATE"));
        channel.runPendingTasks();

        assertThat(compressInFlightUponWrites)
            .isNotEmpty()
            .containsOnly(false);
    }

    @Test
    void failingToWriteTheResponsesShouldCloseTheConnection() {
        List<ImapMessage> processed = new CopyOnWriteArrayList<>();
        Sinks.One<Void> firstCommand = Sinks.one();
        ImapProcessor processor = new ImapProcessor() {
            @Override
            public Mono<Void> processReactive(ImapMessage message, Responder responder, ImapSession session) {
                processed.add(message);
                responder.respond(new ImapResponseMessage() { });
                return firstCommand.asMono();
            }

            @Override
            public void configure(ImapConfiguration imapConfiguration) {
            }
        };
        ImapChannelUpstreamHandler handler = ImapChannelUpstreamHandler.builder()
            .hello("* OK test")
            .processor(processor)
            .encoder((message, composer) -> composer.literal(new Literal() {
                @Override
                public long size() {
                    return 12;
                }

                @Override
                public InputStream getInputStream() throws IOException {
                    throw new IOException("unreadable literal");
                }
            }))
            .compress(false)
            .imapMetrics(new ImapMetrics(new RecordingMetricFactory()))
            .ignoreIDLEUponProcessing(true)
            .heartbeatInterval(Duration.ZERO)
            .reactiveThrottler(new ReactiveThrottler(new NoopGaugeRegistry(), -1, 0))
            .connectionChecks(ImmutableSet.of())
            .proxyRequired(false)
            .imapChannelGroup(new DefaultChannelGroup(GlobalEventExecutor.INSTANCE))
            .build();
        EmbeddedChannel channel = channelWith(handler);

        channel.pipeline().fireChannelRead(FAILING_COMMAND);
        channel.pipeline().fireChannelRead(LONG_COMMAND);
        firstCommand.tryEmitEmpty();
        channel.runPendingTasks();

        assertThat(channel.isOpen())
            .as("the client must not wait for the lost responses")
            .isFalse();
        assertThat(processed)
            .as("the pipelined command must not run once the responses of the previous one are lost")
            .containsExactly(FAILING_COMMAND);
    }

    private static EmbeddedChannel channelWith(ImapChannelUpstreamHandler handler) {
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
                ch.pipeline().addLast(NettyConstants.CORE_HANDLER, handler);
            }
        }) {
            @Override
            protected SocketAddress remoteAddress0() {
                return new InetSocketAddress("10.1.2.3", 40000);
            }
        };
        channel.runPendingTasks();
        return channel;
    }
}
