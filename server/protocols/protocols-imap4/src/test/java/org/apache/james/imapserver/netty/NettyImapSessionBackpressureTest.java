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

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.james.imap.api.ImapConfiguration;
import org.apache.james.imap.api.ImapMessage;
import org.apache.james.imap.api.process.ImapProcessor;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.metrics.api.NoopGaugeRegistry;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableSet;

import io.netty.buffer.Unpooled;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import reactor.core.publisher.Mono;

class NettyImapSessionBackpressureTest {
    private static final int HIGH_WATER_MARK = 1024;

    /**
     * A FETCH checks the writability from a worker thread, while the event loop writes to the socket. This channel
     * runs the given event loop work right after a check that found it not writable, before its caller goes on.
     */
    private static class InterleavedChannel extends EmbeddedChannel {
        private Runnable onceSeenNotWritable = () -> { };

        InterleavedChannel(ImapChannelUpstreamHandler handler) {
            super(handler);
        }

        @Override
        public boolean isWritable() {
            boolean writable = super.isWritable();
            if (!writable) {
                Runnable eventLoopWork = onceSeenNotWritable;
                onceSeenNotWritable = () -> { };
                eventLoopWork.run();
            }
            return writable;
        }

        void fillWriteBuffer() {
            write(Unpooled.wrappedBuffer(new byte[2 * HIGH_WATER_MARK]));
            runPendingTasks();
        }

        void drainWriteBuffer() {
            flush();
            runPendingTasks();
            releaseOutbound();
        }

        @Override
        protected SocketAddress remoteAddress0() {
            return new InetSocketAddress("10.1.2.3", 40000);
        }
    }

    private InterleavedChannel channel;
    private NettyImapSession session;

    @BeforeEach
    void setUp() {
        channel = new InterleavedChannel(ImapChannelUpstreamHandler.builder()
            .hello("* OK test")
            .processor(new ImapProcessor() {
                @Override
                public Mono<Void> processReactive(ImapMessage message, Responder responder, ImapSession session) {
                    return Mono.never();
                }

                @Override
                public void configure(ImapConfiguration imapConfiguration) {
                }
            })
            .encoder((message, composer) -> { })
            .compress(false)
            .imapMetrics(new ImapMetrics(new RecordingMetricFactory()))
            .ignoreIDLEUponProcessing(true)
            .heartbeatInterval(Duration.ZERO)
            .reactiveThrottler(new ReactiveThrottler(new NoopGaugeRegistry(), -1, 0))
            .connectionChecks(ImmutableSet.of())
            .proxyRequired(false)
            .imapChannelGroup(new DefaultChannelGroup(GlobalEventExecutor.INSTANCE))
            .build());
        channel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(HIGH_WATER_MARK / 2, HIGH_WATER_MARK));
        channel.runPendingTasks();
        channel.releaseOutbound();
        session = (NettyImapSession) channel.attr(NettyConstants.IMAP_SESSION_ATTRIBUTE_KEY).get();
    }

    @AfterEach
    void tearDown() {
        channel.finishAndReleaseAll();
    }

    @Test
    void backpressureShouldNotBeNeededWhenWritable() {
        AtomicInteger resumed = new AtomicInteger();

        assertThat(session.backpressureNeeded(resumed::incrementAndGet)).isFalse();
        assertThat(resumed).hasValue(0);
    }

    @Test
    void backpressureShouldLastUntilTheChannelIsWritableAgain() {
        AtomicInteger resumed = new AtomicInteger();
        channel.fillWriteBuffer();

        assertThat(session.backpressureNeeded(resumed::incrementAndGet)).isTrue();
        assertThat(resumed).hasValue(0);

        channel.drainWriteBuffer();
        assertThat(resumed).hasValue(1);
    }

    @Test
    void backpressureShouldNotBeNeededWhenTheChannelBecomesWritableBeforeTheCallbackIsRegistered() {
        AtomicInteger resumed = new AtomicInteger();
        channel.fillWriteBuffer();
        channel.onceSeenNotWritable = channel::drainWriteBuffer;

        boolean backpressureNeeded = session.backpressureNeeded(resumed::incrementAndGet);

        assertThat(resumed)
            .as("the writability event came before the callback was registered")
            .hasValue(0);
        assertThat(backpressureNeeded)
            .as("nothing will call the callback: the caller must go on by itself")
            .isFalse();
    }
}
