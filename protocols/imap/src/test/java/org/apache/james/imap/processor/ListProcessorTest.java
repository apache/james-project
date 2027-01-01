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
package org.apache.james.imap.processor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import org.apache.james.core.Username;
import org.apache.james.imap.api.ImapConstants;
import org.apache.james.imap.api.Tag;
import org.apache.james.imap.api.message.response.ImapResponseMessage;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.process.DefaultMailboxTyper;
import org.apache.james.imap.api.process.ImapProcessor;
import org.apache.james.imap.encode.FakeImapSession;
import org.apache.james.imap.main.PathConverter;
import org.apache.james.imap.message.request.ListRequest;
import org.apache.james.imap.message.request.ListRequest.ListReturnOption;
import org.apache.james.imap.message.request.ListRequest.ListSelectOption;
import org.apache.james.imap.message.response.ListResponse;
import org.apache.james.imap.message.response.MyRightsResponse;
import org.apache.james.imap.message.response.UnpooledStatusResponseFactory;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.SubscriptionManager;
import org.apache.james.mailbox.inmemory.DomainSharedMailboxesFixture;
import org.apache.james.mailbox.inmemory.InMemoryMailboxManager;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;

class ListProcessorTest {
    private static final Username BOB = Username.of("bob");

    private InMemoryMailboxManager mailboxManager;
    private SubscriptionManager subscriptionManager;
    private MailboxSession mailboxSession;
    private FakeImapSession session;
    private ListProcessor<ListRequest> testee;

    @BeforeEach
    void setUp() throws Exception {
        mailboxManager = InMemoryIntegrationResources.defaultResources().getMailboxManager();
        subscriptionManager = mock(SubscriptionManager.class);
        testee = new ListProcessor<>(mailboxManager, new UnpooledStatusResponseFactory(), new RecordingMetricFactory(),
            subscriptionManager, null, new DefaultMailboxTyper(), PathConverter.Factory.DEFAULT);

        mailboxSession = mailboxManager.createSystemSession(BOB);
        session = new FakeImapSession();
        session.authenticated();
        session.setMailboxSession(mailboxSession);

        mailboxManager.createMailbox(MailboxPath.inbox(BOB), mailboxSession);
        mailboxManager.createMailbox(MailboxPath.forUser(BOB, "Drafts"), mailboxSession);
        mailboxManager.createMailbox(MailboxPath.forUser(BOB, "Sent"), mailboxSession);
        mailboxManager.createMailbox(MailboxPath.forUser(BOB, "Sent.2026"), mailboxSession);
    }

    @Test
    void listShouldReturnTheMailboxesMatchingAnyOfThePatterns() {
        assertThat(listedNames(request(ImmutableList.of("INBOX", "Sent.%"), EnumSet.noneOf(ListSelectOption.class))))
            .containsExactlyInAnyOrder("INBOX", "Sent.2026");
    }

    @Test
    void listShouldReturnOnceAMailboxMatchingSeveralPatterns() {
        assertThat(listedNames(request(ImmutableList.of("Sent", "S*", "*"), EnumSet.noneOf(ListSelectOption.class))))
            .containsExactlyInAnyOrder("INBOX", "Drafts", "Sent", "Sent.2026");
    }

    @Test
    void listShouldReturnOnceAMailboxMatchingPatternsOfDistinctNamespaces() {
        assertThat(listedNames(request(ImmutableList.of("Sent", "#private.*"), EnumSet.noneOf(ListSelectOption.class))))
            .containsExactlyInAnyOrder("Sent", "#private.INBOX", "#private.Drafts", "#private.Sent.2026");
    }

    @Test
    void listShouldReturnNothingWhenNoPatternMatches() {
        assertThat(listedNames(request(ImmutableList.of("Unknown", "Other%"), EnumSet.noneOf(ListSelectOption.class))))
            .isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"'', INBOX.Archive", "'', inbox.Archive", "INBOX., %", "inbox., %"})
    void listShouldReturnBothStoredInboxChildCasings(String reference, String pattern) throws Exception {
        // A legacy mailbox can retain a lowercase INBOX component in storage.
        mailboxManager.createMailbox(MailboxPath.forUser(BOB, "INBOX.Archive"), mailboxSession);
        mailboxManager.createMailbox(MailboxPath.forUser(BOB, "inbox.Archive"), mailboxSession);

        assertThat(listedNames(new ListRequest(reference, pattern, new Tag("A1"))))
            .containsExactlyInAnyOrder("INBOX.Archive", "inbox.Archive");
    }

    @Test
    void listShouldCompleteWithoutMailboxResponsesWhenItsOnlyPatternIsUnsupported() {
        assertListCompleted(request(List.of("#unsupported.target"), EnumSet.noneOf(ListSelectOption.class)), List.of());
    }

    @Test
    void listShouldReturnMatchesForSupportedPatternsAlongsideAnUnsupportedPattern() {
        assertListCompleted(request(List.of("#unsupported.target", "Drafts"), EnumSet.noneOf(ListSelectOption.class)), List.of("Drafts"));
    }

    @Test
    void extendedListShouldCompleteWithoutMailboxResponsesWhenNoPatternsRemain() {
        assertListCompleted(request(List.of(), EnumSet.of(ListSelectOption.SUBSCRIBED)), List.of());
    }

    @Test
    void listShouldMatchAnUnqualifiedExactPatternInThePersonalNamespace() throws Exception {
        Username alice = Username.of("alice");
        MailboxSession aliceSession = mailboxManager.createSystemSession(alice);
        MailboxPath sharedDrafts = MailboxPath.forUser(alice, "Drafts");
        mailboxManager.createMailbox(sharedDrafts, aliceSession);
        mailboxManager.setRights(sharedDrafts, MailboxACL.EMPTY.apply(MailboxACL.command()
            .forUser(BOB)
            .rights(MailboxACL.Right.Lookup)
            .asAddition()), aliceSession);

        assertListCompleted(new ListRequest("", "#user.alice.Drafts", new Tag("A1")), List.of("#user.alice.Drafts"));
        assertListCompleted(new ListRequest("", "Drafts", new Tag("A2")), List.of("Drafts"));
    }

    @Test
    void listShouldUseOtherUserNamespaceFromPatternAndRespectLookupRights() throws Exception {
        Username alice = Username.of("alice");
        MailboxSession aliceSession = mailboxManager.createSystemSession(alice);
        MailboxPath visible = MailboxPath.forUser(alice, "Shared.visible");
        mailboxManager.createMailbox(visible, aliceSession);
        mailboxManager.createMailbox(MailboxPath.forUser(alice, "Shared.hidden"), aliceSession);
        mailboxManager.createMailbox(MailboxPath.forUser(BOB, "Shared.visible"), mailboxSession);
        mailboxManager.setRights(visible, MailboxACL.EMPTY.apply(MailboxACL.command()
            .forUser(BOB)
            .rights(MailboxACL.Right.Lookup)
            .asAddition()), aliceSession);

        String pattern = "#user.alice.Shared.%";
        List<String> expected = List.of("#user.alice.Shared.visible");
        assertListCompleted(new ListRequest("", pattern, new Tag("A1")), expected);
        assertListCompleted(new ListRequest("Sent.", pattern, new Tag("A2")), expected);
    }

    @Test
    void listSubscribedShouldReturnOnceASubscriptionMatchingSeveralPatterns() throws Exception {
        when(subscriptionManager.subscriptionsReactive(any())).thenReturn(Flux.just(
            MailboxPath.inbox(BOB), MailboxPath.forUser(BOB, "Sent"), MailboxPath.forUser(BOB, "Ghost")));

        assertThat(listedNames(request(ImmutableList.of("Sent", "*", "INBOX"), EnumSet.of(ListSelectOption.SUBSCRIBED))))
            .containsExactlyInAnyOrder("INBOX", "Sent", "Ghost");
    }

    @Test
    void listRecursiveMatchShouldReturnOnceAParentMatchingSeveralPatterns() throws Exception {
        when(subscriptionManager.subscriptionsReactive(any())).thenReturn(Flux.just(MailboxPath.forUser(BOB, "Sent.2026")));

        List<ListResponse> responses = listResponses(request(ImmutableList.of("Sent", "%"),
            EnumSet.of(ListSelectOption.SUBSCRIBED, ListSelectOption.RECURSIVEMATCH)));

        assertThat(responses).hasSize(1);
        assertThat(responses.get(0).getName()).isEqualTo("Sent");
        assertThat(responses.get(0).getChildInfos()).containsExactly(ListResponse.ChildInfo.SUBSCRIBED);
    }

    @Test
    void listReturnMyRightsShouldReturnTheRightsOnAMailboxSharedWithoutAclEntry() throws Exception {
        InMemoryMailboxManager sharingMailboxManager = DomainSharedMailboxesFixture.resources().getMailboxManager();
        sharingMailboxManager.createMailbox(DomainSharedMailboxesFixture.TEMPLATES,
            sharingMailboxManager.createSystemSession(DomainSharedMailboxesFixture.SHARED_OWNER));
        ListProcessor<ListRequest> sharingTestee = new ListProcessor<>(sharingMailboxManager, new UnpooledStatusResponseFactory(), new RecordingMetricFactory(),
            subscriptionManager, null, new DefaultMailboxTyper(), PathConverter.Factory.DEFAULT);
        FakeImapSession readerSession = new FakeImapSession();
        readerSession.authenticated();
        readerSession.setMailboxSession(sharingMailboxManager.createSystemSession(
            Username.fromLocalPartWithDomain("reader", DomainSharedMailboxesFixture.DOMAIN)));

        ListRequest request = new ListRequest(ImapConstants.LIST_COMMAND, "", ImmutableList.of("*"), new Tag("A1"),
            EnumSet.noneOf(ListSelectOption.class), EnumSet.of(ListReturnOption.MYRIGHTS), Optional.empty());

        assertThat(responses(sharingTestee, readerSession, request).stream()
                .filter(MyRightsResponse.class::isInstance)
                .map(MyRightsResponse.class::cast)
                .map(MyRightsResponse::getMyRights)
                .toList())
            .containsExactly(DomainSharedMailboxesFixture.READ_ONLY);
    }

    private ListRequest request(List<String> patterns, EnumSet<ListSelectOption> selectOptions) {
        return new ListRequest(ImapConstants.LIST_COMMAND, "", patterns, new Tag("A1"),
            selectOptions, EnumSet.noneOf(ListReturnOption.class), Optional.empty());
    }

    private List<String> listedNames(ListRequest request) {
        return listResponses(request).stream()
            .map(ListResponse::getName)
            .toList();
    }

    private void assertListCompleted(ListRequest request, List<String> expectedNames) {
        List<ImapResponseMessage> responses = responses(testee, session, request);
        assertThat(responses.stream()
            .filter(ListResponse.class::isInstance)
            .map(ListResponse.class::cast)
            .map(ListResponse::getName))
            .containsExactlyElementsOf(expectedNames);
        assertThat(responses).hasSize(expectedNames.size() + 1);
        assertThat(responses.getLast()).isInstanceOfSatisfying(StatusResponse.class, status -> {
            assertThat(status.getServerResponseType()).isEqualTo(StatusResponse.Type.OK);
            assertThat(status.getTag()).isEqualTo(request.getTag());
        });
    }

    private List<ListResponse> listResponses(ListRequest request) {
        return responses(testee, session, request).stream()
            .filter(ListResponse.class::isInstance)
            .map(ListResponse.class::cast)
            .toList();
    }

    private List<ImapResponseMessage> responses(ListProcessor<ListRequest> processor, FakeImapSession imapSession, ListRequest request) {
        List<ImapResponseMessage> responses = new ArrayList<>();
        processor.processRequestReactive(request, imapSession, new ImapProcessor.Responder() {
            @Override
            public void respond(ImapResponseMessage message) {
                responses.add(message);
            }

            @Override
            public void flush() {
            }
        }).block();
        return responses;
    }
}
