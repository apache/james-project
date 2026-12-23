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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MailboxSessionUtil;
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

class DomainImplicitRightsProviderTest {
    private static final Username BOB = Username.of("bob@domain.tld");
    private static final Username OWNER = Username.of("shared@domain.tld");
    private static final Rfc4314Rights READ_ONLY = new Rfc4314Rights(Right.Lookup, Right.Read);
    private static final MailboxQuery ALL_MAILBOXES = MailboxQuery.builder().matchesAllMailboxNames().build();
    private static final MailboxQuery.UserBound SHARED_IN_THE_DOMAIN = MailboxQuery.builder()
        .namespace("#Shared")
        .username(OWNER)
        .matchesAllMailboxNames()
        .build()
        .asUserBound();

    private final DomainImplicitRightsProvider testee = new DomainImplicitRightsProvider("#Shared", "shared", READ_ONLY);
    private final MailboxMapper mailboxMapper = mock(MailboxMapper.class);
    private final MailboxSession bobSession = MailboxSessionUtil.create(BOB);

    private Mailbox mailbox(String namespace, Username owner) {
        return new Mailbox(new MailboxPath(namespace, owner, "Templates"), UidValidity.of(1), TestId.of(1));
    }

    @Test
    void usersOfTheDomainShouldHoldTheRights() {
        assertThat(testee.rights(BOB, mailbox("#Shared", OWNER))).isEqualTo(READ_ONLY);
    }

    @Test
    void usersOfOtherDomainsShouldHoldNoRights() {
        assertThat(testee.rights(Username.of("bob@other.tld"), mailbox("#Shared", OWNER))).isEqualTo(MailboxACL.NO_RIGHTS);
    }

    @Test
    void usersWithoutDomainShouldHoldNoRights() {
        assertThat(testee.rights(Username.of("bob"), mailbox("#Shared", Username.of("shared")))).isEqualTo(MailboxACL.NO_RIGHTS);
    }

    @Test
    void theMailboxesOfTheOwnerInOtherNamespacesShouldNotBeShared() {
        assertThat(testee.rights(BOB, mailbox("#private", OWNER))).isEqualTo(MailboxACL.NO_RIGHTS);
    }

    @Test
    void theMailboxesOfOtherUsersInTheNamespaceShouldNotBeShared() {
        assertThat(testee.rights(BOB, mailbox("#Shared", Username.of("alice@domain.tld")))).isEqualTo(MailboxACL.NO_RIGHTS);
    }

    @Test
    void shouldFindTheMailboxesOfTheDomain() {
        Mailbox shared = mailbox("#Shared", OWNER);
        when(mailboxMapper.findMailboxWithPathLike(any())).thenReturn(Flux.empty());
        when(mailboxMapper.findMailboxWithPathLike(SHARED_IN_THE_DOMAIN)).thenReturn(Flux.just(shared));

        assertThat(testee.findMailboxes(mailboxMapper, ALL_MAILBOXES, Right.Lookup, bobSession).collectList().block())
            .containsExactly(shared);
    }

    @Test
    void shouldReadNothingForPersonalMailboxes() {
        assertThat(testee.findMailboxes(mailboxMapper, MailboxQuery.privateMailboxesBuilder(bobSession).matchesAllMailboxNames().build(), Right.Lookup, bobSession)
                .collectList().block())
            .isEmpty();
        verifyNoInteractions(mailboxMapper);
    }

    @Test
    void shouldReadNothingForAnotherNamespace() {
        assertThat(testee.findMailboxes(mailboxMapper, MailboxQuery.builder().namespace("#Other").matchesAllMailboxNames().build(), Right.Lookup, bobSession)
                .collectList().block())
            .isEmpty();
        verifyNoInteractions(mailboxMapper);
    }

    @Test
    void shouldReadNothingForAnotherUser() {
        assertThat(testee.findMailboxes(mailboxMapper, MailboxQuery.builder().username(Username.of("alice@domain.tld")).matchesAllMailboxNames().build(), Right.Lookup, bobSession)
                .collectList().block())
            .isEmpty();
        verifyNoInteractions(mailboxMapper);
    }

    @Test
    void shouldReadNothingForARightItDoesNotGrant() {
        assertThat(testee.findMailboxes(mailboxMapper, ALL_MAILBOXES, Right.Insert, bobSession).collectList().block())
            .isEmpty();
        verifyNoInteractions(mailboxMapper);
    }

    @Test
    void usersOfTheDomainShouldBeSubscribedByDefault() {
        assertThat(testee.subscribedByDefault(BOB)).containsExactly(SHARED_IN_THE_DOMAIN);
    }

    @Test
    void usersWithoutDomainShouldNotBeSubscribedByDefault() {
        assertThat(testee.subscribedByDefault(Username.of("bob"))).isEmpty();
    }
}
