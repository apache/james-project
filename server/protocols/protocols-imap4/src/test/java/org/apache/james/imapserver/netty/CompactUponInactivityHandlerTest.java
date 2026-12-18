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

import static org.apache.james.imapserver.netty.NettyConstants.IMAP_SESSION_ATTRIBUTE_KEY;
import static org.apache.james.imapserver.netty.NettyConstants.LINEARIZER_ATTRIBUTE_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.api.process.SelectedMailbox;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

class CompactUponInactivityHandlerTest {
    private static final Duration DELAY = Duration.ofMillis(50);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(5);
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final SelectedMailbox.CompactionSettings SETTINGS = new SelectedMailbox.CompactionSettings(3000, 500);

    private static final String COMPACTIONS = "compactions";

    private RecordingMetricFactory metricFactory;
    private EmbeddedChannel channel;
    private ImapSession session;
    private SelectedMailbox selected;
    private ImapChannelUpstreamHandler.ImapLinerarizer linearizer;

    @BeforeEach
    void setUp() {
        metricFactory = new RecordingMetricFactory();
        session = mock(ImapSession.class);
        selected = mock(SelectedMailbox.class);
        linearizer = new ImapChannelUpstreamHandler.ImapLinerarizer();
        channel = new EmbeddedChannel(new CompactUponInactivityHandler(DELAY, SETTINGS, metricFactory.generate(COMPACTIONS)));
        channel.attr(IMAP_SESSION_ATTRIBUTE_KEY).set(session);
        channel.attr(LINEARIZER_ATTRIBUTE_KEY).set(linearizer);
        when(selected.canCompactUponInactivity(SETTINGS)).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        channel.finishAndReleaseAll();
    }

    // The idle timer of an EmbeddedChannel only fires when its scheduled tasks are run
    private void awaitCompactions(int count) {
        await().atMost(TIMEOUT).pollInterval(POLL_INTERVAL).untilAsserted(() -> {
            channel.runScheduledPendingTasks();
            verify(selected, count == 1 ? atLeastOnce() : times(count)).compactUponInactivity(SETTINGS);
        });
    }

    private void assertNoCompactionDuring(Duration duration, Runnable onPoll) {
        await().during(duration).atMost(duration.plus(TIMEOUT)).pollInterval(POLL_INTERVAL).untilAsserted(() -> {
            onPoll.run();
            channel.runScheduledPendingTasks();
            verify(selected, never()).compactUponInactivity(SETTINGS);
        });
    }

    private void assertNoCompactionDuring(Duration duration) {
        assertNoCompactionDuring(duration, () -> { });
    }

    private void readFromClient() {
        channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {'a'}));
        channel.readInbound();
    }

    @Test
    void shouldCompactTheSelectedMailboxOnceTheClientIsInactive() {
        when(session.getSelected()).thenReturn(selected);

        awaitCompactions(1);
    }

    @Test
    void shouldNotCompactWhileTheClientIsActive() {
        channel.finishAndReleaseAll();
        channel = new EmbeddedChannel(new CompactUponInactivityHandler(Duration.ofMillis(500), SETTINGS, metricFactory.generate(COMPACTIONS)));
        channel.attr(IMAP_SESSION_ATTRIBUTE_KEY).set(session);
        channel.attr(LINEARIZER_ATTRIBUTE_KEY).set(linearizer);
        when(session.getSelected()).thenReturn(selected);

        assertNoCompactionDuring(Duration.ofSeconds(1), this::readFromClient);
    }

    @Test
    void shouldNotCompactWhenThereIsNothingToCompact() {
        when(session.getSelected()).thenReturn(selected);
        when(selected.canCompactUponInactivity(SETTINGS)).thenReturn(false);

        assertNoCompactionDuring(DELAY.multipliedBy(5));
    }

    @Test
    void shouldCompactAgainWhenSomethingBecameCompactableWhileInactive() {
        when(session.getSelected()).thenReturn(selected);
        when(selected.canCompactUponInactivity(SETTINGS)).thenReturn(true, false, false, true, false);

        awaitCompactions(2);
    }

    @Test
    void shouldCompactOffTheEventLoop() {
        when(session.getSelected()).thenReturn(selected);
        AtomicReference<Thread> compactingThread = new AtomicReference<>();
        doAnswer(invocation -> {
            compactingThread.set(Thread.currentThread());
            return true;
        }).when(selected).compactUponInactivity(SETTINGS);

        awaitCompactions(1);

        // The embedded event loop runs on the test thread
        assertThat(compactingThread.get()).isNotEqualTo(Thread.currentThread());
    }

    @Test
    void shouldIgnoreSessionsWithoutSelectedMailbox() {
        when(session.getSelected()).thenReturn(null);

        assertNoCompactionDuring(DELAY.multipliedBy(3));

        assertThat(channel.isOpen()).isTrue();
    }

    @Test
    void shouldIgnoreChannelsWithoutSession() {
        channel.attr(IMAP_SESSION_ATTRIBUTE_KEY).set(null);

        assertNoCompactionDuring(DELAY.multipliedBy(3));

        assertThat(channel.isOpen()).isTrue();
    }

    @Test
    void shouldNotCompactWhileARequestIsExecuting() {
        when(session.getSelected()).thenReturn(selected);
        linearizer.isExecutingRequest.set(true);

        assertNoCompactionDuring(DELAY.multipliedBy(5));
    }

    @Test
    void shouldCompactOnceTheExecutingRequestCompletesWithoutNewInput() {
        when(session.getSelected()).thenReturn(selected);
        linearizer.isExecutingRequest.set(true);
        assertNoCompactionDuring(DELAY.multipliedBy(2));

        linearizer.isExecutingRequest.set(false);

        awaitCompactions(1);
    }

    @Test
    void shouldCompactWhileIdling() {
        when(session.getSelected()).thenReturn(selected);
        when(selected.isIdling()).thenReturn(true);
        linearizer.isExecutingRequest.set(true);

        awaitCompactions(1);
    }

    @Test
    void compactionsShouldBeCounted() {
        when(session.getSelected()).thenReturn(selected);
        when(selected.compactUponInactivity(SETTINGS)).thenReturn(true);

        await().atMost(TIMEOUT).pollInterval(POLL_INTERVAL).untilAsserted(() -> {
            channel.runScheduledPendingTasks();
            assertThat(metricFactory.countFor(COMPACTIONS)).isPositive();
        });
    }

    @Test
    void attemptsCompactingNothingShouldNotBeCounted() {
        when(session.getSelected()).thenReturn(selected);
        when(selected.compactUponInactivity(SETTINGS)).thenReturn(false);

        awaitCompactions(1);

        assertThat(metricFactory.countFor(COMPACTIONS)).isZero();
    }

    @Test
    void compactionFailuresShouldNotCloseTheConnection() {
        when(session.getSelected()).thenReturn(selected);
        doAnswer(invocation -> {
            throw new RuntimeException("boom");
        }).when(selected).compactUponInactivity(SETTINGS);

        awaitCompactions(1);

        assertThat(channel.isOpen()).isTrue();
    }
}
