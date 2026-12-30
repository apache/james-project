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
package org.apache.james.mailbox.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxCountLimit;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.store.mail.MailboxMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

class MailboxCountLimiterTest {
    private static final int LIMIT = 16000;
    private static final MailboxPath PATH = MailboxPath.forUser(Username.of("bob"), "mailbox");

    private final AtomicLong mailboxes = new AtomicLong();
    private final AtomicInteger counts = new AtomicInteger();
    private final MailboxMapper mapper = mock(MailboxMapper.class);
    private final MailboxCountLimiter testee = new MailboxCountLimiter(new MailboxCountLimit(LIMIT));

    @BeforeEach
    void setUp() {
        when(mapper.countMailboxes(any(), any())).thenReturn(Mono.fromCallable(() -> {
            counts.incrementAndGet();
            return mailboxes.get();
        }));
    }

    @Test
    void creatingMailboxesUpToTheLimitShouldSeldomCountThem() {
        for (int i = 0; i < LIMIT; i++) {
            add(1);
        }

        assertThatThrownBy(() -> add(1)).hasMessageContaining("16000");
        assertThat(counts.get()).isLessThan(100);
    }

    @Test
    void refusedCreationsShouldNotAllCountTheMailboxes() {
        mailboxes.set(LIMIT);

        for (int i = 0; i < 1000; i++) {
            assertThatThrownBy(() -> add(1)).hasMessageContaining("16000");
        }
        assertThat(counts.get()).isLessThan(100);
    }

    @Test
    void refusingManyMailboxesShouldNotRefuseTheNextOne() {
        mailboxes.set(LIMIT - 10);

        assertThatThrownBy(() -> add(11)).hasMessageContaining("16000");
        assertThatCode(() -> add(1)).doesNotThrowAnyException();
    }

    private void add(int count) {
        testee.assertCanAdd(mapper, PATH, count, Mono.just(count)).block();
        mailboxes.addAndGet(count);
    }
}
