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

package org.apache.james.mailbox.inmemory.manager;

import static org.apache.james.mailbox.fixture.MailboxFixture.ALICE;
import static org.apache.james.mailbox.fixture.MailboxFixture.BOB;
import static org.apache.james.mailbox.fixture.MailboxFixture.BOB_2;
import static org.apache.james.mailbox.fixture.MailboxFixture.INBOX_ALICE;
import static org.apache.james.mailbox.fixture.MailboxFixture.INBOX_BOB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;

import org.apache.james.core.quota.QuotaCountUsage;
import org.apache.james.core.quota.QuotaSizeLimit;
import org.apache.james.core.quota.QuotaSizeUsage;
import org.apache.james.events.EventBusTestFixture;
import org.apache.james.events.InVMEventBus;
import org.apache.james.events.MemoryEventDeadLetters;
import org.apache.james.events.delivery.InVmEventDelivery;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.events.MailboxEvents.MailboxRenamed;
import org.apache.james.mailbox.exception.OverQuotaException;
import org.apache.james.mailbox.inmemory.quota.InMemoryCurrentQuotaManager;
import org.apache.james.mailbox.model.CurrentQuotas;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.QuotaOperation;
import org.apache.james.mailbox.model.QuotaRoot;
import org.apache.james.mailbox.store.user.model.Subscription;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.mime4j.dom.Message;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

class InMemoryMoveQuotaTest {
    private InVMEventBus eventBus;
    private InMemoryCurrentQuotaManager currentQuotaManager;
    private InMemoryIntegrationResources resources;
    private MailboxManager mailboxManager;
    private MailboxSession aliceSession;
    private MailboxSession bobSession;

    @BeforeEach
    void setUp() throws Exception {
        eventBus = spy(new InVMEventBus(new InVmEventDelivery(new RecordingMetricFactory()), EventBusTestFixture.RETRY_BACKOFF_CONFIGURATION, new MemoryEventDeadLetters()));
        resources = InMemoryIntegrationResources.builder()
            .preProvisionnedFakeAuthenticator()
            .fakeAuthorizator()
            .eventBus(eventBus)
            .defaultAnnotationLimits()
            .defaultMessageParser()
            .scanningSearchIndex()
            .noPreDeletionHooks()
            .storeQuotaManager()
            .currentQuotaManagerDecorator(manager -> {
                currentQuotaManager = spy(manager);
                return currentQuotaManager;
            })
            .build();
        mailboxManager = resources.getMailboxManager();
        aliceSession = mailboxManager.createSystemSession(ALICE);
        bobSession = mailboxManager.createSystemSession(BOB);
        mailboxManager.createMailbox(INBOX_ALICE, aliceSession);
        mailboxManager.createMailbox(INBOX_BOB, bobSession);
        mailboxManager.createMailbox(BOB_2, bobSession);
        mailboxManager.applyRightsCommand(INBOX_ALICE, MailboxACL.command().forUser(BOB)
            .rights(MailboxACL.Right.Lookup, MailboxACL.Right.Read, MailboxACL.Right.Insert, MailboxACL.Right.CreateMailbox)
            .asAddition(), aliceSession);
        mailboxManager.getMailbox(INBOX_BOB, bobSession)
            .appendMessage(MessageManager.AppendCommand.from(Message.Builder.of()
                .setSubject("test")
                .setBody("a body longer than the quota", StandardCharsets.UTF_8)), bobSession);
    }

    @Test
    void moveToAnotherQuotaRootShouldRespectItsQuota() throws Exception {
        resources.getMaxQuotaManager().setMaxStorage(resources.getQuotaRootResolver().getQuotaRoot(INBOX_ALICE), QuotaSizeLimit.size(10));

        assertThatThrownBy(() -> mailboxManager.moveMessages(MessageRange.all(), INBOX_BOB, INBOX_ALICE, bobSession))
            .isInstanceOf(OverQuotaException.class);
        assertThat(mailboxManager.getMailbox(INBOX_BOB, bobSession).getMessageCount(bobSession)).isEqualTo(1);
    }

    @Test
    void renameIntoAnotherQuotaRootShouldRespectItsQuota() throws Exception {
        mailboxManager.moveMessages(MessageRange.all(), INBOX_BOB, BOB_2, bobSession);
        resources.getMaxQuotaManager().setMaxStorage(resources.getQuotaRootResolver().getQuotaRoot(INBOX_ALICE), QuotaSizeLimit.size(10));

        assertThatThrownBy(() -> mailboxManager.renameMailbox(BOB_2, aliceChild(), bobSession))
            .isInstanceOf(OverQuotaException.class);
        assertThat(Mono.from(mailboxManager.mailboxExists(BOB_2, bobSession)).block()).isTrue();
        assertThat(Mono.from(mailboxManager.mailboxExists(aliceChild(), aliceSession)).block()).isFalse();
    }

    @Test
    void renameRefusedByTheDestinationQuotaShouldNotCreateParents() throws Exception {
        mailboxManager.moveMessages(MessageRange.all(), INBOX_BOB, BOB_2, bobSession);
        resources.getMaxQuotaManager().setMaxStorage(resources.getQuotaRootResolver().getQuotaRoot(INBOX_ALICE), QuotaSizeLimit.size(10));
        MailboxPath missingParent = MailboxPath.forUser(ALICE, "INBOX.missing");

        assertThatThrownBy(() -> mailboxManager.renameMailbox(BOB_2, missingParent.child("bob2", '.'), bobSession))
            .isInstanceOf(OverQuotaException.class);
        assertThat(Mono.from(mailboxManager.mailboxExists(missingParent, aliceSession)).block()).isFalse();
        assertThat(Mono.from(mailboxManager.mailboxExists(BOB_2, bobSession)).block()).isTrue();
    }

    @Test
    void renameIntoAnotherQuotaRootShouldMoveTheQuotaUsage() throws Exception {
        mailboxManager.moveMessages(MessageRange.all(), INBOX_BOB, BOB_2, bobSession);
        QuotaRoot bobRoot = resources.getQuotaRootResolver().getQuotaRoot(INBOX_BOB);
        QuotaRoot aliceRoot = resources.getQuotaRootResolver().getQuotaRoot(INBOX_ALICE);
        long messageSize = resources.getCurrentQuotaManager().getCurrentStorage(bobRoot).block().asLong();

        mailboxManager.renameMailbox(BOB_2, aliceChild(), bobSession);

        assertThat(resources.getCurrentQuotaManager().getCurrentQuotas(bobRoot).block())
            .isEqualTo(new CurrentQuotas(QuotaCountUsage.count(0), QuotaSizeUsage.size(0)));
        assertThat(resources.getCurrentQuotaManager().getCurrentQuotas(aliceRoot).block())
            .isEqualTo(new CurrentQuotas(QuotaCountUsage.count(1), QuotaSizeUsage.size(messageSize)));
    }

    @Test
    void renameShouldMoveTheQuotaUsageEvenWhenTheRenamedEventFails() throws Exception {
        mailboxManager.moveMessages(MessageRange.all(), INBOX_BOB, BOB_2, bobSession);
        QuotaRoot bobRoot = resources.getQuotaRootResolver().getQuotaRoot(INBOX_BOB);
        QuotaRoot aliceRoot = resources.getQuotaRootResolver().getQuotaRoot(INBOX_ALICE);
        long messageSize = resources.getCurrentQuotaManager().getCurrentStorage(bobRoot).block().asLong();
        doReturn(Mono.error(new RuntimeException("event dispatch failure")))
            .when(eventBus).dispatch(any(MailboxRenamed.class), anySet());

        assertThatThrownBy(() -> mailboxManager.renameMailbox(BOB_2, aliceChild(), bobSession));

        assertThat(Mono.from(mailboxManager.mailboxExists(aliceChild(), aliceSession)).block()).isTrue();
        assertThat(resources.getCurrentQuotaManager().getCurrentQuotas(bobRoot).block())
            .isEqualTo(new CurrentQuotas(QuotaCountUsage.count(0), QuotaSizeUsage.size(0)));
        assertThat(resources.getCurrentQuotaManager().getCurrentQuotas(aliceRoot).block())
            .isEqualTo(new CurrentQuotas(QuotaCountUsage.count(1), QuotaSizeUsage.size(messageSize)));
    }

    @Test
    void renameShouldDispatchEventsAndRenameSubscriptionsEvenWhenTheQuotaUsageCannotBeMoved() throws Exception {
        mailboxManager.moveMessages(MessageRange.all(), INBOX_BOB, BOB_2, bobSession);
        resources.getMailboxManager().getMapperFactory().getSubscriptionMapper(bobSession)
            .saveReactive(new Subscription(BOB, BOB_2.asEscapedString())).block();
        doReturn(Mono.error(new RuntimeException("current quota store failure")))
            .when(currentQuotaManager).decrease(any(QuotaOperation.class));

        mailboxManager.renameMailbox(BOB_2, aliceChild(), MailboxManager.RenameOption.RENAME_SUBSCRIPTIONS, bobSession);

        verify(eventBus).dispatch(any(MailboxRenamed.class), anySet());
        assertThat(resources.getMailboxManager().getMapperFactory().getSubscriptionMapper(bobSession).findSubscriptionsForUserReactive(BOB).collectList().block())
            .containsOnly(new Subscription(BOB, aliceChild().asEscapedString()));
    }

    private MailboxPath aliceChild() {
        return MailboxPath.forUser(ALICE, "INBOX.bob2");
    }

    @Test
    void moveWithinAQuotaRootShouldBeAllowedWhenOverQuota() throws Exception {
        resources.getMaxQuotaManager().setMaxStorage(resources.getQuotaRootResolver().getQuotaRoot(INBOX_BOB), QuotaSizeLimit.size(10));

        mailboxManager.moveMessages(MessageRange.all(), INBOX_BOB, BOB_2, bobSession);

        assertThat(mailboxManager.getMailbox(BOB_2, bobSession).getMessageCount(bobSession)).isEqualTo(1);
    }
}
