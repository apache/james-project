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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.core.Username;
import org.apache.james.imap.api.Tag;
import org.apache.james.imap.api.message.request.ImapRequest;
import org.apache.james.imap.api.process.ImapSession.SessionId;
import org.apache.james.imap.message.request.CheckRequest;
import org.apache.james.imap.message.request.NoopRequest;
import org.apache.james.imapserver.netty.IMAPCommandsThrottler.ThrottlerConfiguration;
import org.apache.james.imapserver.netty.IMAPCommandsThrottler.ThrottlerConfigurationEntry;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.protocols.lib.mock.ConfigLoader;
import org.apache.james.util.ClassLoaderUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableMap;

import io.netty.channel.embedded.EmbeddedChannel;

class IMAPCommandsThrottlerTest {
    @Nested
    class ConfigTest {
        @Test
        void shouldLoad() throws Exception {
            HierarchicalConfiguration<ImmutableNode> config = ConfigLoader.getConfig(ClassLoaderUtils.getSystemResourceAsSharedStream("commandsThrottling.xml"));

            var selectEntry = new ThrottlerConfigurationEntry(Optional.of("APPEND"), 25, Duration.ofMillis(2), Duration.ofMinutes(10), Duration.ofSeconds(1));
            var appendEntry = new ThrottlerConfigurationEntry(Optional.empty(), 5, Duration.ofMillis(10), Duration.ofMinutes(5), Duration.ofSeconds(2));

            assertThat(ThrottlerConfiguration.from(config))
                .isEqualTo(ThrottlerConfiguration.from(
                    ImmutableMap.of(
                        "SELECT", selectEntry,
                        "APPEND", appendEntry)));
        }
    }

    @Nested
    class DelayTest {
        @Test
        void shouldNotDelayWhenBelowThreshold() {
            var selectEntry = new ThrottlerConfigurationEntry(Optional.empty(), 25, Duration.ofMillis(2), Duration.ofMinutes(10), Duration.ofSeconds(1));

            assertThat(selectEntry.delayMSFor(24)).isZero();
        }

        @Test
        void shouldDelayWhenThreshold() {
            var selectEntry = new ThrottlerConfigurationEntry(Optional.empty(), 25, Duration.ofMillis(2), Duration.ofMinutes(10), Duration.ofSeconds(1));

            assertThat(selectEntry.delayMSFor(25)).isEqualTo(50);
        }

        @Test
        void shouldAdditionalDelayWhenAboveThreshold() {
            var selectEntry = new ThrottlerConfigurationEntry(Optional.empty(), 25, Duration.ofMillis(2), Duration.ofMinutes(10), Duration.ofSeconds(1));

            assertThat(selectEntry.delayMSFor(26)).isEqualTo(52);
        }

        @Test
        void shouldNotExceedMaximumDelay() {
            var selectEntry = new ThrottlerConfigurationEntry(Optional.empty(), 25, Duration.ofMillis(2), Duration.ofMinutes(10), Duration.ofSeconds(1));

            assertThat(selectEntry.delayMSFor(2600)).isEqualTo(1000);
        }
    }

    @Nested
    class ObservationPeriodTest {
        private static final Duration PERIOD = Duration.ofMinutes(10);
        private static final ImapRequest NOOP = new NoopRequest(new Tag("a1"));
        private static final ImapRequest CHECK = new CheckRequest(new Tag("a2"));

        private EmbeddedChannel channel;

        @BeforeEach
        void setUp() {
            // One NOOP per period is not delayed, the next ones are for longer than the test
            var noopEntry = new ThrottlerConfigurationEntry(Optional.of("CHECK"), 1, Duration.ofHours(1), PERIOD, Duration.ofHours(1));
            channel = new EmbeddedChannel(new IMAPCommandsThrottler(ThrottlerConfiguration.from(ImmutableMap.of("NOOP", noopEntry))));
            channel.freezeTime();

            MailboxSession mailboxSession = mock(MailboxSession.class);
            when(mailboxSession.getUser()).thenReturn(Username.of("bob"));
            NettyImapSession session = new NettyImapSession(channel, null, false, SessionId.generate());
            session.authenticated();
            session.setMailboxSession(mailboxSession);
            channel.attr(NettyConstants.IMAP_SESSION_ATTRIBUTE_KEY).set(session);
        }

        private boolean isDelayed(ImapRequest request) {
            channel.writeInbound(request);
            return channel.readInbound() == null;
        }

        private void elapse(Duration duration) {
            channel.advanceTimeBy(duration.toMillis(), TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();
        }

        @Test
        void shouldResetDelayAfterEachObservationPeriod() {
            for (int period = 0; period < 3; period++) {
                assertThat(isDelayed(NOOP)).isFalse();
                assertThat(isDelayed(NOOP)).isTrue();
                elapse(PERIOD);
            }
        }

        @Test
        void resetOnShouldKeepObservationPeriods() {
            assertThat(isDelayed(NOOP)).isFalse();
            elapse(PERIOD.dividedBy(2));
            assertThat(isDelayed(CHECK)).isFalse();
            assertThat(isDelayed(NOOP)).isFalse();
            assertThat(isDelayed(NOOP)).isTrue();

            elapse(PERIOD.dividedBy(2));
            assertThat(isDelayed(NOOP)).isFalse();
            assertThat(isDelayed(NOOP)).isTrue();

            elapse(PERIOD);
            assertThat(isDelayed(NOOP)).isFalse();
        }
    }
}
