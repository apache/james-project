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

import java.nio.charset.StandardCharsets;

import org.apache.james.core.Domain;
import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.events.MailboxEvents.MailboxSubscribedEvent;
import org.apache.james.mailbox.events.MailboxEvents.MailboxUnsubscribedEvent;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.ComposedMessageId;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxMetaData;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MultimailboxesSearchQuery;
import org.apache.james.mailbox.model.SearchOptions;
import org.apache.james.mailbox.model.SearchQuery;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.store.ImplicitRightsProvider;
import org.apache.james.mailbox.store.StoreMailboxManager;
import org.apache.james.mailbox.store.StoreSubscriptionManager;
import org.apache.james.mailbox.store.event.MailboxSubscriptionListener;
import org.apache.james.mailbox.store.mail.MailboxMapper;
import org.apache.james.mailbox.util.EventCollector;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.util.streams.Limit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class ImplicitRightsProviderTest {
    private static final Domain DOMAIN = DomainSharedMailboxesFixture.DOMAIN;
    private static final Domain OTHER_DOMAIN = Domain.of("other.tld");
    private static final String SHARED_NAMESPACE = DomainSharedMailboxesFixture.SHARED_NAMESPACE;
    private static final Username SHARED_OWNER = DomainSharedMailboxesFixture.SHARED_OWNER;
    private static final Username BOB = Username.fromLocalPartWithDomain("bob", DOMAIN);
    private static final Username ALICE = Username.fromLocalPartWithDomain("alice", DOMAIN);
    private static final Username CEDRIC = Username.fromLocalPartWithDomain("cedric", OTHER_DOMAIN);
    private static final MailboxPath TEMPLATES = DomainSharedMailboxesFixture.TEMPLATES;
    private static final MailboxPath TEMPLATES_SALES = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates.Sales");
    private static final MailboxPath OWNER_INBOX = MailboxPath.inbox(SHARED_OWNER);
    private static final MailboxPath BOB_FOLDER = MailboxPath.forUser(BOB, "folder");
    private static final Rfc4314Rights READ_ONLY = DomainSharedMailboxesFixture.READ_ONLY;

    private InMemoryIntegrationResources resources;
    private StoreMailboxManager mailboxManager;
    private StoreSubscriptionManager subscriptionManager;
    private EventCollector eventCollector;
    private MailboxSession ownerSession;
    private MailboxSession bobSession;
    private MailboxSession aliceSession;
    private MailboxSession cedricSession;
    private MailboxId templatesId;
    private MessageId templateMessageId;

    @BeforeEach
    void setUp() throws Exception {
        use(DomainSharedMailboxesFixture.resources());

        resources.getEventBus().register(new MailboxSubscriptionListener(subscriptionManager, mailboxManager.getSessionProvider(), mailboxManager.getMapperFactory()));
        eventCollector = new EventCollector();
        resources.getEventBus().register(eventCollector);

        templatesId = mailboxManager.createMailbox(TEMPLATES, ownerSession).get();
        mailboxManager.createMailbox(TEMPLATES_SALES, ownerSession);
        mailboxManager.createMailbox(OWNER_INBOX, ownerSession);
        mailboxManager.createMailbox(BOB_FOLDER, bobSession);

        templateMessageId = appendTemplate();
    }

    private MessageId appendTemplate() throws Exception {
        ComposedMessageId composedMessageId = mailboxManager.getMailbox(TEMPLATES, ownerSession)
            .appendMessage(MessageManager.AppendCommand.builder()
                .build(Message.Builder.of()
                    .setSubject("template")
                    .setBody("hello", StandardCharsets.UTF_8)), ownerSession)
            .getId();
        return composedMessageId.getMessageId();
    }

    private void use(InMemoryIntegrationResources newResources) {
        resources = newResources;
        mailboxManager = resources.getMailboxManager();
        subscriptionManager = new StoreSubscriptionManager(mailboxManager.getMapperFactory(), mailboxManager.getMapperFactory(),
            resources.getEventBus(), resources.getStoreRightManager());
        ownerSession = mailboxManager.createSystemSession(SHARED_OWNER);
        bobSession = mailboxManager.createSystemSession(BOB);
        aliceSession = mailboxManager.createSystemSession(ALICE);
        cedricSession = mailboxManager.createSystemSession(CEDRIC);
    }

    private ImmutableList<MailboxPath> listedPaths(MailboxSession session) {
        return mailboxManager.search(MailboxQuery.builder().matchesAllMailboxNames().build(), MailboxManager.MailboxSearchFetchType.Minimal, session)
            .map(MailboxMetaData::getPath)
            .collect(ImmutableList.toImmutableList())
            .block();
    }

    private ImmutableList<MessageId> searchPersonal(MailboxSession session) {
        return Flux.from(mailboxManager.search(MultimailboxesSearchQuery.from(SearchQuery.matchAll())
                    .inNamespace(new MultimailboxesSearchQuery.PersonalNamespace(session))
                    .build(), session, SearchOptions.limit(Limit.limit(256))))
            .collect(ImmutableList.toImmutableList())
            .block();
    }

    private ImmutableList<MessageId> searchAll(MailboxSession session) {
        return Flux.from(mailboxManager.search(MultimailboxesSearchQuery.from(SearchQuery.matchAll()).build(), session, SearchOptions.limit(Limit.limit(256))))
            .collect(ImmutableList.toImmutableList())
            .block();
    }

    @Nested
    class Rights {
        @Test
        void myRightsShouldReturnTheImplicitRights() throws Exception {
            assertThat(mailboxManager.myRights(TEMPLATES, bobSession)).isEqualTo(READ_ONLY);
        }

        @Test
        void myRightsByIdShouldReturnTheImplicitRights() {
            assertThat(Mono.from(mailboxManager.myRights(templatesId, bobSession)).block()).isEqualTo(READ_ONLY);
        }

        @Test
        void myRightsShouldAddTheImplicitRightsToTheExplicitOnes() throws Exception {
            mailboxManager.applyRightsCommand(TEMPLATES, MailboxACL.command().forUser(ALICE).rights(Right.Insert).asAddition(), ownerSession);

            assertThat(mailboxManager.myRights(TEMPLATES, aliceSession)).isEqualTo(new Rfc4314Rights(Right.Lookup, Right.Read, Right.Insert));
        }

        @Test
        void myRightsShouldBeEmptyForAUserTheProviderGrantsNothing() throws Exception {
            assertThat(mailboxManager.myRights(TEMPLATES, cedricSession)).isEqualTo(MailboxACL.NO_RIGHTS);
        }

        @Test
        void theProviderShouldNotChangeTheRightsOnOtherMailboxes() throws Exception {
            assertThat(mailboxManager.myRights(OWNER_INBOX, bobSession)).isEqualTo(MailboxACL.NO_RIGHTS);
        }

        @Test
        void readersShouldReadTheMessages() throws Exception {
            assertThat(mailboxManager.getMailbox(TEMPLATES, bobSession).getMessageCount(bobSession)).isEqualTo(1);
        }
    }

    @Nested
    class Listing {
        @Test
        void searchShouldListTheSharedMailboxes() {
            assertThat(listedPaths(bobSession)).contains(TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void searchShouldListTheUserOwnMailboxesToo() {
            assertThat(listedPaths(bobSession)).containsExactlyInAnyOrder(BOB_FOLDER, TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void searchShouldListTheSharedMailboxesToTheirOwnerToo() {
            assertThat(listedPaths(ownerSession)).containsExactlyInAnyOrder(OWNER_INBOX, TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void searchShouldNotListMailboxesTheProviderGrantsNothingOn() {
            assertThat(listedPaths(cedricSession)).doesNotContain(TEMPLATES, TEMPLATES_SALES, OWNER_INBOX);
        }

        // JMAP refuses an ACL entry without rights
        @Test
        void searchShouldExposeNoAclEntryToReaders() {
            assertThat(mailboxManager.search(MailboxQuery.builder().matchesAllMailboxNames().build(), MailboxManager.MailboxSearchFetchType.Minimal, bobSession)
                    .filter(metaData -> metaData.getPath().equals(TEMPLATES))
                    .map(MailboxMetaData::getResolvedAcls)
                    .collectList()
                    .block())
                .containsExactly(MailboxACL.EMPTY);
        }

        @Test
        void searchShouldListAMailboxAlsoSharedExplicitlyOnce() throws Exception {
            mailboxManager.applyRightsCommand(TEMPLATES, MailboxACL.command().forUser(ALICE).rights(Right.Lookup, Right.Read, Right.Insert).asAddition(), ownerSession);

            assertThat(listedPaths(aliceSession)).containsOnlyOnce(TEMPLATES);
        }

        @Test
        void searchOfPrivateMailboxesShouldNotListTheSharedMailboxes() {
            assertThat(mailboxManager.search(MailboxQuery.privateMailboxesBuilder(bobSession).matchesAllMailboxNames().build(), bobSession)
                    .map(MailboxMetaData::getPath)
                    .collectList()
                    .block())
                .containsExactly(BOB_FOLDER);
        }

        @Test
        void searchAcrossMailboxesShouldIncludeTheSharedMailboxes() {
            assertThat(searchAll(bobSession)).containsExactly(templateMessageId);
        }

        @Test
        void searchAcrossMailboxesShouldNotIncludeMailboxesTheProviderGrantsNothingOn() {
            assertThat(searchAll(cedricSession)).isEmpty();
        }

        @Test
        void searchAcrossPersonalMailboxesShouldNotIncludeTheSharedMailboxes() {
            assertThat(searchPersonal(bobSession)).isEmpty();
        }
    }

    @Nested
    class CustomProvider {
        // Finds the mailboxes of the owner for everyone, but only bob holds rights on them
        private final ImplicitRightsProvider onlyForBob = new ImplicitRightsProvider() {
            @Override
            public Rfc4314Rights rights(Username user, Mailbox mailbox) {
                return user.equals(BOB) && mailbox.getUser().equals(SHARED_OWNER) ? READ_ONLY : MailboxACL.NO_RIGHTS;
            }

            @Override
            public Flux<Mailbox> findMailboxes(MailboxMapper mailboxMapper, MailboxQuery query, Right right, MailboxSession session) {
                return mailboxMapper.findMailboxWithPathLike(MailboxQuery.builder()
                    .namespace(SHARED_NAMESPACE)
                    .username(SHARED_OWNER)
                    .matchesAllMailboxNames()
                    .build()
                    .asUserBound());
            }
        };

        @BeforeEach
        void useTheCustomProvider() throws Exception {
            use(DomainSharedMailboxesFixture.resources(onlyForBob));
            mailboxManager.createMailbox(TEMPLATES, ownerSession);
            mailboxManager.createMailbox(BOB_FOLDER, bobSession);
        }

        @Test
        void shouldListTheMailboxesItGrantsRightsOn() {
            assertThat(listedPaths(bobSession)).containsExactlyInAnyOrder(BOB_FOLDER, TEMPLATES);
        }

        @Test
        void shouldNotListTheMailboxesItFindsWithoutGrantingRightsOnThem() {
            assertThat(listedPaths(aliceSession)).isEmpty();
        }

        @Test
        void aPersonalSearchShouldLeaveOutTheOtherMailboxesItFinds() throws Exception {
            MessageId messageId = appendTemplate();

            assertThat(searchAll(bobSession)).containsExactly(messageId);
            assertThat(searchPersonal(bobSession)).isEmpty();
        }

        @Test
        void shouldNotSubscribeByDefaultUnlessAsked() throws Exception {
            assertThat(subscriptionManager.subscriptions(bobSession)).isEmpty();
        }

        @Test
        void shouldKeepTheOrdinaryMeaningOfSubscriptionsUnlessAsked() throws Exception {
            subscriptionManager.subscribe(bobSession, TEMPLATES);
            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactly(TEMPLATES);

            subscriptionManager.unsubscribe(bobSession, TEMPLATES);
            assertThat(subscriptionManager.subscriptions(bobSession)).isEmpty();
        }
    }

    @Nested
    class Subscriptions {
        @Test
        void sharedMailboxesShouldBeSubscribedByDefault() throws Exception {
            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void sharedMailboxesShouldBeSubscribedByDefaultReactive() throws Exception {
            assertThat(Flux.from(subscriptionManager.subscriptionsReactive(bobSession)).collectList().block())
                .containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void sharedMailboxesShouldNotBeSubscribedForAUserTheProviderGrantsNothing() throws Exception {
            assertThat(subscriptionManager.subscriptions(cedricSession)).isEmpty();
        }

        @Test
        void ordinarySubscriptionsShouldStillBeListed() throws Exception {
            subscriptionManager.subscribe(bobSession, BOB_FOLDER);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactlyInAnyOrder(BOB_FOLDER, TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void ordinaryUnsubscribeShouldStillWork() throws Exception {
            subscriptionManager.subscribe(bobSession, BOB_FOLDER);
            subscriptionManager.unsubscribe(bobSession, BOB_FOLDER);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void unsubscribeShouldHideASharedMailbox() throws Exception {
            subscriptionManager.unsubscribe(bobSession, TEMPLATES_SALES);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactly(TEMPLATES);
        }

        @Test
        void unsubscribeReactiveShouldHideASharedMailbox() throws Exception {
            Flux.from(subscriptionManager.unsubscribeReactive(TEMPLATES_SALES, bobSession)).blockLast();

            assertThat(Flux.from(subscriptionManager.subscriptionsReactive(bobSession)).collectList().block())
                .containsExactly(TEMPLATES);
        }

        @Test
        void unsubscribeShouldHideASharedMailboxForThatUserOnly() throws Exception {
            subscriptionManager.unsubscribe(bobSession, TEMPLATES_SALES);

            assertThat(subscriptionManager.subscriptions(aliceSession)).containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void subscribeShouldShowAHiddenSharedMailboxAgain() throws Exception {
            subscriptionManager.unsubscribe(bobSession, TEMPLATES_SALES);
            subscriptionManager.subscribe(bobSession, TEMPLATES_SALES);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void subscribeReactiveShouldShowAHiddenSharedMailboxAgain() throws Exception {
            Flux.from(subscriptionManager.unsubscribeReactive(TEMPLATES_SALES, bobSession)).blockLast();
            Flux.from(subscriptionManager.subscribeReactive(TEMPLATES_SALES, bobSession)).blockLast();

            assertThat(Flux.from(subscriptionManager.subscriptionsReactive(bobSession)).collectList().block())
                .containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void subscribingAnAlreadySubscribedSharedMailboxShouldBeANoop() throws Exception {
            subscriptionManager.subscribe(bobSession, TEMPLATES);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void hidingAParentShouldHideItsSubFolders() throws Exception {
            subscriptionManager.unsubscribe(bobSession, TEMPLATES);

            assertThat(subscriptionManager.subscriptions(bobSession)).isEmpty();
        }

        @Test
        void showingASubFolderShouldShowItsParent() throws Exception {
            subscriptionManager.unsubscribe(bobSession, TEMPLATES);
            subscriptionManager.subscribe(bobSession, TEMPLATES_SALES);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES);
        }

        @Test
        void creatingASharedMailboxWithItsSubscriptionShouldNotHideIt() throws Exception {
            MailboxPath templatesMarketing = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates.Marketing");
            mailboxManager.createMailbox(templatesMarketing, MailboxManager.CreateOption.CREATE_SUBSCRIPTION, ownerSession);

            assertThat(subscriptionManager.subscriptions(ownerSession)).contains(templatesMarketing);
        }

        @Test
        void creatingAHiddenSharedMailboxWithItsSubscriptionShouldShowIt() throws Exception {
            MailboxPath templatesMarketing = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates.Marketing");
            subscriptionManager.unsubscribe(ownerSession, templatesMarketing);
            mailboxManager.createMailbox(templatesMarketing, MailboxManager.CreateOption.CREATE_SUBSCRIPTION, ownerSession);

            assertThat(subscriptionManager.subscriptions(ownerSession)).contains(templatesMarketing);
        }

        @Test
        void aHiddenMailboxDeletedLaterShouldNotComeBack() throws Exception {
            subscriptionManager.unsubscribe(bobSession, TEMPLATES_SALES);
            mailboxManager.deleteMailbox(TEMPLATES_SALES, ownerSession);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactly(TEMPLATES);
        }

        @Test
        void aDeletedSharedMailboxShouldNoLongerBeSubscribed() throws Exception {
            mailboxManager.deleteMailbox(TEMPLATES_SALES, ownerSession);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactly(TEMPLATES);
        }

        // Documents a property of the opt-out: it is kept by path
        @Test
        void aMailboxRecreatedWithTheNameOfAHiddenOneShouldStayHidden() throws Exception {
            subscriptionManager.unsubscribe(bobSession, TEMPLATES_SALES);
            mailboxManager.deleteMailbox(TEMPLATES_SALES, ownerSession);
            mailboxManager.createMailbox(TEMPLATES_SALES, ownerSession);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactly(TEMPLATES);
        }

        // Documents a property of the opt-out, accepted for a first version: a sub-folder created later is a new mailbox
        @Test
        void aSubFolderCreatedUnderAHiddenMailboxShouldShowUp() throws Exception {
            MailboxPath templatesMarketing = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates.Marketing");
            subscriptionManager.unsubscribe(bobSession, TEMPLATES);
            mailboxManager.createMailbox(templatesMarketing, ownerSession);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactly(templatesMarketing);
        }

        // Documents a property of the opt-out, accepted for a first version: it is kept by path, a renamed mailbox shows up again
        @Test
        void aRenamedHiddenMailboxShouldShowUpAgain() throws Exception {
            MailboxPath renamed = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates.Marketing");
            subscriptionManager.unsubscribe(bobSession, TEMPLATES_SALES);
            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactly(TEMPLATES);

            mailboxManager.renameMailbox(TEMPLATES_SALES, renamed, ownerSession);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactlyInAnyOrder(TEMPLATES, renamed);
        }

        @Test
        void aSubscribedMailboxMovedWhereTheUserIsSubscribedByDefaultShouldStaySubscribed() throws Exception {
            MailboxPath moved = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates.folder");
            allowBobToCreateSharedMailboxes();
            subscriptionManager.subscribe(bobSession, BOB_FOLDER);

            mailboxManager.renameMailbox(BOB_FOLDER, moved, MailboxManager.RenameOption.RENAME_SUBSCRIPTIONS, bobSession);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES, moved);
        }

        @Test
        void aSubscribedMailboxMovedToAPathTheUserHidShouldStaySubscribed() throws Exception {
            MailboxPath moved = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates.folder");
            allowBobToCreateSharedMailboxes();
            subscriptionManager.unsubscribe(bobSession, moved);
            subscriptionManager.subscribe(bobSession, BOB_FOLDER);

            mailboxManager.renameMailbox(BOB_FOLDER, moved, MailboxManager.RenameOption.RENAME_SUBSCRIPTIONS, bobSession);

            assertThat(subscriptionManager.subscriptions(bobSession)).containsExactlyInAnyOrder(TEMPLATES, TEMPLATES_SALES, moved);
        }

        @Test
        void aHiddenMailboxMovedToAnOrdinaryPathShouldStayUnsubscribed() throws Exception {
            subscriptionManager.unsubscribe(ownerSession, TEMPLATES_SALES);

            mailboxManager.renameMailbox(TEMPLATES_SALES, MailboxPath.forUser(SHARED_OWNER, "Sales"),
                MailboxManager.RenameOption.RENAME_SUBSCRIPTIONS, ownerSession);

            assertThat(subscriptionManager.subscriptions(ownerSession)).containsExactly(TEMPLATES);
        }

        @Test
        void aHiddenMailboxShouldStayHiddenForTheUserRenamingIt() throws Exception {
            MailboxPath renamed = new MailboxPath(SHARED_NAMESPACE, SHARED_OWNER, "Templates.Marketing");
            subscriptionManager.unsubscribe(ownerSession, TEMPLATES_SALES);

            mailboxManager.renameMailbox(TEMPLATES_SALES, renamed, MailboxManager.RenameOption.RENAME_SUBSCRIPTIONS, ownerSession);

            assertThat(subscriptionManager.subscriptions(ownerSession)).containsExactly(TEMPLATES);
        }

        private void allowBobToCreateSharedMailboxes() throws Exception {
            mailboxManager.applyRightsCommand(TEMPLATES,
                MailboxACL.command().forUser(BOB).rights(Right.CreateMailbox).asAddition(), ownerSession);
        }

        @Test
        void unsubscribeShouldDispatchAnEventToTheReader() throws Exception {
            subscriptionManager.unsubscribe(bobSession, TEMPLATES_SALES);

            assertThat(eventCollector.getEvents())
                .anyMatch(event -> event instanceof MailboxUnsubscribedEvent unsubscribed
                    && unsubscribed.getUsername().equals(BOB)
                    && unsubscribed.getMailboxPath().equals(TEMPLATES_SALES));
        }

        @Test
        void subscribeShouldDispatchAnEventToTheReader() throws Exception {
            subscriptionManager.unsubscribe(bobSession, TEMPLATES_SALES);
            subscriptionManager.subscribe(bobSession, TEMPLATES_SALES);

            assertThat(eventCollector.getEvents())
                .anyMatch(event -> event instanceof MailboxSubscribedEvent subscribed
                    && subscribed.getUsername().equals(BOB)
                    && subscribed.getMailboxPath().equals(TEMPLATES_SALES));
        }

        @Test
        void subscribeShouldNotDispatchAnEventForAUserTheProviderGrantsNothing() throws Exception {
            subscriptionManager.subscribe(cedricSession, TEMPLATES);

            assertThat(eventCollector.getEvents()).noneMatch(MailboxSubscribedEvent.class::isInstance);
        }
    }
}
