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

import static org.apache.james.mailbox.fixture.MailboxFixture.ALICE;
import static org.apache.james.mailbox.fixture.MailboxFixture.BOB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MailboxSessionUtil;
import org.apache.james.mailbox.acl.UnionMailboxACLResolver;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.TestId;
import org.apache.james.mailbox.model.UidValidity;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.store.mail.MailboxMapper;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;

class ImplicitRightsProviderAggregateTest {
    private static final MailboxQuery ALL_MAILBOXES = MailboxQuery.builder().matchesAllMailboxNames().build();
    private static final ImplicitRightsProvider EVERYONE_WRITES = new ImplicitRightsProvider() {
        @Override
        public Rfc4314Rights rights(Username user, Mailbox mailbox) {
            return new Rfc4314Rights(Right.Write);
        }

        @Override
        public Flux<Mailbox> findMailboxes(MailboxMapper mailboxMapper, MailboxQuery query, Right right, MailboxSession session) {
            return mailboxMapper.list();
        }
    };

    private final MailboxMapper mailboxMapper = mock(MailboxMapper.class);
    private final MailboxSession aliceSession = MailboxSessionUtil.create(ALICE);
    private final Mailbox ofAlice = new Mailbox(MailboxPath.inbox(ALICE), UidValidity.of(1), TestId.of(1));
    private final Mailbox ofBob = new Mailbox(MailboxPath.inbox(BOB), UidValidity.of(1), TestId.of(2));

    @Test
    void theDefaultsShouldGrantEveryRightToTheOwner() throws Exception {
        assertThat(ImplicitRightsProviderAggregate.withDefaults(new UnionMailboxACLResolver()).rights(ALICE, ofAlice))
            .isEqualTo(MailboxACL.FULL_RIGHTS);
    }

    @Test
    void theDefaultsShouldGrantNoRightWithoutAclEntry() throws Exception {
        assertThat(ImplicitRightsProviderAggregate.withDefaults(new UnionMailboxACLResolver()).rights(ALICE, ofBob))
            .isEqualTo(MailboxACL.NO_RIGHTS);
    }

    @Test
    void rightsShouldBeTheUnionOfTheOnesOfTheProviders() throws Exception {
        ofBob.setACL(new MailboxACL(new MailboxACL.Entry(ALICE.asString(), Right.Lookup, Right.Read)));

        assertThat(ImplicitRightsProviderAggregate.withDefaults(new UnionMailboxACLResolver(), EVERYONE_WRITES).rights(ALICE, ofBob))
            .isEqualTo(new Rfc4314Rights(Right.Lookup, Right.Read, Right.Write));
    }

    @Test
    void aMailboxSeveralProvidersFindShouldBeReturnedOnce() {
        when(mailboxMapper.findMailboxWithPathLike(any())).thenReturn(Flux.just(ofAlice));
        when(mailboxMapper.findNonPersonalMailboxes(ALICE, Right.Lookup)).thenReturn(Flux.just(ofBob));
        when(mailboxMapper.list()).thenReturn(Flux.just(ofAlice, ofBob));

        assertThat(ImplicitRightsProviderAggregate.withDefaults(new UnionMailboxACLResolver(), EVERYONE_WRITES)
                .findMailboxes(mailboxMapper, ALL_MAILBOXES, Right.Lookup, aliceSession)
                .collectList()
                .block())
            .containsExactly(ofAlice, ofBob);
    }

    @Test
    void theDefaultsShouldSubscribeToNothing() {
        assertThat(ImplicitRightsProviderAggregate.withDefaults(new UnionMailboxACLResolver()).subscribedByDefault(ALICE)).isEmpty();
    }
}
