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

package org.apache.james.adapter.mailbox;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.core.Username;
import org.apache.james.mailbox.DelegatedSendAs;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.inmemory.InMemoryMailboxManager;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.store.DelegatedSendAsImpl;
import org.apache.james.mailbox.store.StoreSubscriptionManager;
import org.apache.james.user.memory.MemoryDelegationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

class DelegatedSendAsUsernameChangeTaskStepTest {
    private static final Username ALICE = Username.of("alice@domain.tld");
    private static final Username BOB = Username.of("bob@domain.tld");
    private static final Username ROBERT = Username.of("robert@domain.tld");
    private static final Username CEDRIC = Username.of("cedric@domain.tld");

    private InMemoryMailboxManager mailboxManager;
    private MemoryDelegationStore delegationStore;
    private DelegatedSendAs delegatedSendAs;
    private DelegatedSendAsUsernameChangeTaskStep testee;
    private MailboxUsernameChangeTaskStep mailboxStep;

    @BeforeEach
    void setUp() {
        InMemoryIntegrationResources resources = InMemoryIntegrationResources.builder()
            .preProvisionnedFakeAuthenticator()
            .fakeAuthorizator()
            .inVmEventBus()
            .defaultAnnotationLimits()
            .defaultMessageParser()
            .scanningSearchIndex()
            .noPreDeletionHooks()
            .storeQuotaManager()
            .readOnlyAnnotations(DelegatedSendAsImpl.READ_ONLY_ANNOTATIONS)
            .build();
        mailboxManager = resources.getMailboxManager();
        delegationStore = new MemoryDelegationStore();
        delegatedSendAs = new DelegatedSendAsImpl(mailboxManager, mailboxManager.getMapperFactory());
        testee = new DelegatedSendAsUsernameChangeTaskStep(delegationStore, delegatedSendAs, mailboxManager);
        mailboxStep = new MailboxUsernameChangeTaskStep(mailboxManager,
            new StoreSubscriptionManager(mailboxManager.getMapperFactory(), mailboxManager.getMapperFactory(), resources.getEventBus()));
    }

    // Steps run by ascending priority
    private void changeUsername(Username oldUsername, Username newUsername) {
        Mono.from(testee.changeUsername(oldUsername, newUsername)).block();
        Mono.from(mailboxStep.changeUsername(oldUsername, newUsername)).block();
    }

    private boolean hasInbox(Username username) {
        return Mono.from(mailboxManager.mailboxExists(MailboxPath.inbox(username), mailboxManager.createSystemSession(username))).block();
    }

    private void delegate(Username delegator, Username delegatee, boolean sendAs) {
        Mono.from(delegationStore.addAuthorizedUser(delegator, delegatee)).block();
        Mono.from(delegatedSendAs.setSendAs(delegator, delegatee, sendAs)).block();
    }

    private boolean canSendAs(Username delegator, Username delegatee) {
        return Mono.from(delegatedSendAs.canSendAs(delegator, delegatee)).block();
    }

    private void createInbox(Username username) throws Exception {
        mailboxManager.createMailbox(MailboxPath.inbox(username), MailboxManager.CreateOption.NONE, mailboxManager.createSystemSession(username));
    }

    @Test
    void shouldMigrateTheRestrictionOfARenamedDelegatee() {
        delegate(ALICE, BOB, false);

        Mono.from(testee.changeUsername(BOB, ROBERT)).block();

        assertThat(canSendAs(ALICE, ROBERT)).isFalse();
        assertThat(canSendAs(ALICE, BOB)).isTrue();
    }

    @Test
    void shouldNotRestrictARenamedDelegateeWhoCouldSendAs() {
        delegate(ALICE, BOB, true);
        delegate(ALICE, CEDRIC, false);

        Mono.from(testee.changeUsername(BOB, ROBERT)).block();

        assertThat(canSendAs(ALICE, ROBERT)).isTrue();
        assertThat(canSendAs(ALICE, CEDRIC)).isFalse();
    }

    @Test
    void shouldCopyTheRestrictionsOfARenamedDelegatorWhoseNewInboxExists() throws Exception {
        delegate(BOB, CEDRIC, false);
        createInbox(ROBERT);

        Mono.from(testee.changeUsername(BOB, ROBERT)).block();

        assertThat(canSendAs(ROBERT, CEDRIC)).isFalse();
    }

    @Test
    void shouldNotCreateTheInboxOfARenamedDelegator() throws Exception {
        // The mailbox step renames the INBOX, restrictions included
        delegate(BOB, CEDRIC, false);

        Mono.from(testee.changeUsername(BOB, ROBERT)).block();

        assertThat(Mono.from(mailboxManager.mailboxExists(MailboxPath.inbox(ROBERT), mailboxManager.createSystemSession(ROBERT))).block())
            .isFalse();
    }

    @Test
    void renamingADelegatorShouldKeepTheRestrictions() throws Exception {
        createInbox(BOB);
        delegate(BOB, CEDRIC, false);

        changeUsername(BOB, ROBERT);

        assertThat(canSendAs(ROBERT, CEDRIC)).isFalse();
        assertThat(hasInbox(BOB)).isFalse();
    }

    @Test
    void renamingADelegatorWhoseNewInboxExistsShouldKeepTheRestrictions() throws Exception {
        createInbox(BOB);
        delegate(BOB, CEDRIC, false);
        createInbox(ROBERT);

        changeUsername(BOB, ROBERT);

        assertThat(canSendAs(ROBERT, CEDRIC)).isFalse();
    }

    @Test
    void renamingADelegateeShouldKeepItsRestriction() throws Exception {
        createInbox(ALICE);
        delegate(ALICE, BOB, false);

        changeUsername(BOB, ROBERT);

        assertThat(canSendAs(ALICE, ROBERT)).isFalse();
    }

    @Test
    void shouldDoNothingWithoutDelegation() {
        Mono.from(testee.changeUsername(BOB, ROBERT)).block();

        assertThat(canSendAs(ALICE, ROBERT)).isTrue();
    }
}
