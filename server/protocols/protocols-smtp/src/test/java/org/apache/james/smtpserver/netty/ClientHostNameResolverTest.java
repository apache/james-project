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

package org.apache.james.smtpserver.netty;

import static org.apache.james.protocols.api.ProtocolSession.State.Connection;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.james.dnsservice.api.DNSService;
import org.apache.james.protocols.api.ProtocolTransport;
import org.apache.james.protocols.smtp.SMTPConfigurationImpl;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.SMTPSessionImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

class ClientHostNameResolverTest {
    private DNSService dns;
    private SMTPSession session;
    private ClientHostNameResolver testee;

    @BeforeEach
    void setUp() throws Exception {
        dns = mock(DNSService.class);
        session = newSession();
        testee = new ClientHostNameResolver(dns, ReverseDnsConfiguration.DEFAULT);
    }

    private SMTPSession newSession() throws Exception {
        ProtocolTransport transport = mock(ProtocolTransport.class);
        when(transport.getRemoteAddress())
            .thenReturn(new InetSocketAddress(InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, 1}), 4242));
        return new SMTPSessionImpl(transport, new SMTPConfigurationImpl());
    }

    private void awaitResolution() throws Exception {
        session.getAttachment(SMTPSession.REMOTE_HOST_NAME, Connection).orElseThrow().get(10, TimeUnit.SECONDS);
    }

    @Test
    void shouldExposeTheHostNameWithoutTrailingDot() throws Exception {
        when(dns.getConfirmedHostName(any())).thenReturn(Optional.of("mx.sender.tld."));

        testee.resolveInBackground(session);
        awaitResolution();

        assertThat(session.getRemoteHostName()).contains("mx.sender.tld");
    }

    @Test
    void shouldExposeNoHostNameWhenNone() throws Exception {
        when(dns.getConfirmedHostName(any())).thenReturn(Optional.empty());

        testee.resolveInBackground(session);
        awaitResolution();

        assertThat(session.getRemoteHostName()).isEmpty();
    }

    @Test
    void shouldExposeNoHostNameUponDnsFailure() throws Exception {
        when(dns.getConfirmedHostName(any())).thenThrow(new RuntimeException("DNS failure"));

        testee.resolveInBackground(session);
        awaitResolution();

        assertThat(session.getRemoteHostName()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"mx.sender.tld (injected)", "mx\\@.sender.tld", "192.0.2.1", "2001:db8::1", ""})
    void shouldIgnoreInvalidHostNames(String hostName) throws Exception {
        when(dns.getConfirmedHostName(any())).thenReturn(Optional.of(hostName));

        testee.resolveInBackground(session);
        awaitResolution();

        assertThat(session.getRemoteHostName()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"mx.sender.tld", "1-2-3-4.sender.tld", "192.0.2.a", "_mx.sender.tld"})
    void shouldAcceptValidHostNames(String hostName) throws Exception {
        when(dns.getConfirmedHostName(any())).thenReturn(Optional.of(hostName));

        testee.resolveInBackground(session);
        awaitResolution();

        assertThat(session.getRemoteHostName()).contains(hostName);
    }

    @Test
    void shouldIgnoreTooLongHostNames() throws Exception {
        when(dns.getConfirmedHostName(any())).thenReturn(Optional.of("a".repeat(256)));

        testee.resolveInBackground(session);
        awaitResolution();

        assertThat(session.getRemoteHostName()).isEmpty();
    }

    @Test
    void shouldNeitherWaitForASlowDnsNorHoldItsThreadPastTheTimeout() throws Exception {
        CountDownLatch neverReleased = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        when(dns.getConfirmedHostName(any())).thenAnswer(invocation -> {
            try {
                neverReleased.await();
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
            return Optional.empty();
        });
        testee = new ClientHostNameResolver(dns, new ReverseDnsConfiguration(true, Duration.ofMillis(200)));

        // Would hang if done on the calling thread
        testee.resolveInBackground(session);
        assertThat(session.getRemoteHostName()).isEmpty();

        awaitResolution();
        assertThat(session.getRemoteHostName()).isEmpty();
        assertThat(interrupted.await(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void shouldResolveOnDedicatedThreads() throws Exception {
        when(dns.getConfirmedHostName(any())).thenAnswer(invocation -> Optional.of(Thread.currentThread().getName()));

        testee.resolveInBackground(session);
        awaitResolution();

        assertThat(session.getRemoteHostName().orElseThrow()).startsWith("smtp-reverse-dns");
    }

    @Test
    void shouldExposeNoHostNameWithoutWaitingWhenTooManyResolutions() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        when(dns.getConfirmedHostName(any())).thenAnswer(invocation -> {
            started.countDown();
            released.await();
            return Optional.of("mx.sender.tld");
        });
        Scheduler oneThreadAndOneSlot = Schedulers.newBoundedElastic(1, 1, "saturated-reverse-dns");
        try {
            testee = new ClientHostNameResolver(dns, new ReverseDnsConfiguration(true, Duration.ofMinutes(5)), oneThreadAndOneSlot);
            SMTPSession running = newSession();
            SMTPSession queued = newSession();
            testee.resolveInBackground(running);
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            testee.resolveInBackground(queued);

            testee.resolveInBackground(session);
            awaitResolution();
            assertThat(session.getRemoteHostName()).isEmpty();

            released.countDown();
            queued.getAttachment(SMTPSession.REMOTE_HOST_NAME, Connection).orElseThrow().get(10, TimeUnit.SECONDS);
            assertThat(running.getRemoteHostName()).contains("mx.sender.tld");
            assertThat(queued.getRemoteHostName()).contains("mx.sender.tld");
        } finally {
            released.countDown();
            oneThreadAndOneSlot.dispose();
        }
    }

    @Test
    void cancelShouldInterruptTheRunningResolutionAndNeverStartAQueuedOne() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch neverReleased = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        when(dns.getConfirmedHostName(any()))
            .thenAnswer(invocation -> {
                started.countDown();
                try {
                    neverReleased.await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                }
                return Optional.empty();
            })
            .thenReturn(Optional.of("mx.sender.tld"));
        Scheduler oneThreadAndOneSlot = Schedulers.newBoundedElastic(1, 1, "cancelled-reverse-dns");
        try {
            testee = new ClientHostNameResolver(dns, new ReverseDnsConfiguration(true, Duration.ofMinutes(5)), oneThreadAndOneSlot);
            SMTPSession running = newSession();
            SMTPSession queued = newSession();
            testee.resolveInBackground(running);
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            testee.resolveInBackground(queued);

            testee.cancel(queued);
            testee.cancel(running);

            assertThat(interrupted.await(10, TimeUnit.SECONDS)).isTrue();
            // The only thread is available again
            testee.resolveInBackground(session);
            awaitResolution();
            assertThat(session.getRemoteHostName()).contains("mx.sender.tld");
            assertThat(queued.getRemoteHostName()).isEmpty();
            verify(dns, times(2)).getConfirmedHostName(any());
        } finally {
            oneThreadAndOneSlot.dispose();
        }
    }

    @Test
    void shouldNotResolveWhenDisabled() {
        testee = new ClientHostNameResolver(dns, new ReverseDnsConfiguration(false, Duration.ofSeconds(2)));

        testee.resolveInBackground(session);

        assertThat(session.getRemoteHostName()).isEmpty();
        verifyNoInteractions(dns);
    }
}
