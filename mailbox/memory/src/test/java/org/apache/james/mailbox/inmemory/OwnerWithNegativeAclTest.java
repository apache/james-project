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

package org.apache.james.mailbox.inmemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.events.MailboxEvents.MailboxSubscribedEvent;
import org.apache.james.mailbox.exception.InsufficientRightsException;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.ComposedMessageId;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxMetaData;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MultimailboxesSearchQuery;
import org.apache.james.mailbox.model.SearchOptions;
import org.apache.james.mailbox.model.SearchQuery;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.store.StoreSubscriptionManager;
import org.apache.james.mailbox.util.EventCollector;
import org.apache.james.util.streams.Limit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A negative ACL entry protects a mailbox from its owner too. The owner still finds the mailbox, and manages its ACL.
 */
class OwnerWithNegativeAclTest {
    private static final Username ALICE = Username.of("alice@domain.tld");
    private static final MailboxPath PROTECTED = MailboxPath.forUser(ALICE, "protected");

    private InMemoryIntegrationResources resources;
    private InMemoryMailboxManager mailboxManager;
    private MailboxSession session;
    private MailboxId mailboxId;
    private MessageId messageId;

    @BeforeEach
    void setUp() throws Exception {
        resources = InMemoryIntegrationResources.defaultResources();
        mailboxManager = resources.getMailboxManager();
        session = mailboxManager.createSystemSession(ALICE);
        mailboxId = mailboxManager.createMailbox(PROTECTED, session).get();
        messageId = append().getMessageId();

        mailboxManager.applyRightsCommand(PROTECTED, MailboxACL.command()
            .key(new MailboxACL.EntryKey(ALICE.asString(), MailboxACL.NameType.user, true))
            .rights(MailboxACL.FULL_RIGHTS)
            .asAddition(), session);
    }

    private ComposedMessageId append() throws Exception {
        return mailboxManager.getMailbox(mailboxId, session)
            .appendMessage(MessageManager.AppendCommand.builder()
                .build("Subject: test\r\n\r\nbody".getBytes(StandardCharsets.UTF_8)), session)
            .getId();
    }

    @Test
    void rightsByPathShouldBeFull() throws Exception {
        assertThat(mailboxManager.myRights(PROTECTED, session)).isEqualTo(MailboxACL.FULL_RIGHTS);
    }

    @Test
    void rightsByIdShouldHonourTheNegativeEntry() {
        assertThat(Mono.from(mailboxManager.myRights(mailboxId, session)).block()).isEqualTo(MailboxACL.NO_RIGHTS);
    }

    @Test
    void appendShouldBeRefused() {
        assertThatThrownBy(this::append).isInstanceOf(InsufficientRightsException.class);
    }

    @Test
    void theMailboxShouldStillBeListed() {
        assertThat(mailboxManager.search(MailboxQuery.privateMailboxesBuilder(session).matchesAllMailboxNames().build(), session)
                .map(MailboxMetaData::getPath)
                .collectList()
                .block())
            .containsExactly(PROTECTED);
        assertThat(mailboxManager.search(MailboxQuery.builder().matchesAllMailboxNames().build(), session)
                .map(MailboxMetaData::getPath)
                .collectList()
                .block())
            .containsExactly(PROTECTED);
    }

    @Test
    void searchAcrossMailboxesShouldStillFindItsMessages() {
        assertThat(Flux.from(mailboxManager.search(MultimailboxesSearchQuery.from(SearchQuery.matchAll()).build(), session, SearchOptions.limit(Limit.limit(10))))
                .collectList()
                .block())
            .containsExactly(messageId);
    }

    @Test
    void theAclShouldStillBeManaged() {
        assertThatCode(() -> mailboxManager.applyRightsCommand(PROTECTED, MailboxACL.command()
                .forUser(Username.of("bob@domain.tld"))
                .rights(MailboxACL.Right.Read)
                .asAddition(), session))
            .doesNotThrowAnyException();
    }

    @Test
    void subscribingShouldStillDispatchAnEvent() throws Exception {
        EventCollector eventCollector = new EventCollector();
        resources.getEventBus().register(eventCollector);

        new StoreSubscriptionManager(mailboxManager.getMapperFactory(), mailboxManager.getMapperFactory(), resources.getEventBus())
            .subscribe(session, PROTECTED);

        assertThat(eventCollector.getEvents()).hasAtLeastOneElementOfType(MailboxSubscribedEvent.class);
    }
}
