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
package org.apache.james.mailbox.lucene.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.inmemory.InMemoryId;
import org.apache.james.mailbox.inmemory.InMemoryMessageId;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.ComposedMessageId;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.MultimailboxesSearchQuery;
import org.apache.james.mailbox.model.SearchQuery;
import org.apache.james.mailbox.searchhighligt.SearchHighLighterContract;
import org.apache.james.mailbox.searchhighligt.SearchHighlighter;
import org.apache.james.mailbox.searchhighligt.SearchHighlighterConfiguration;
import org.apache.james.mailbox.searchhighligt.SearchSnippet;
import org.apache.james.mailbox.store.StoreMailboxManager;
import org.apache.james.mailbox.store.StoreMessageManager;
import org.apache.james.mailbox.store.extractor.JsoupTextExtractor;
import org.apache.james.mailbox.store.search.MessageSearchIndex;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.util.lambdas.Throwing;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;

class LuceneMemorySearchHighLighterTest implements SearchHighLighterContract {
    private MessageSearchIndex messageSearchIndex;
    private StoreMailboxManager storeMailboxManager;
    private StoreMessageManager inboxMessageManager;
    private LuceneSearchHighlighter testee;

    @BeforeEach
    public void setUp() throws Exception {
        final MessageId.Factory messageIdFactory = new InMemoryMessageId.Factory();
        InMemoryIntegrationResources resources = InMemoryIntegrationResources.builder()
            .preProvisionnedFakeAuthenticator()
            .fakeAuthorizator()
            .inVmEventBus()
            .defaultAnnotationLimits()
            .defaultMessageParser()
            .listeningSearchIndex(Throwing.function(preInstanciationStage -> new LuceneMessageSearchIndex(
                preInstanciationStage.getMapperFactory(), new InMemoryId.Factory(), new ByteBuffersDirectory(),
                messageIdFactory,
                preInstanciationStage.getSessionProvider(), new JsoupTextExtractor())))
            .noPreDeletionHooks()
            .storeQuotaManager()
            .build();
        storeMailboxManager = resources.getMailboxManager();
        messageSearchIndex = resources.getSearchIndex();
        testee = new LuceneSearchHighlighter(((LuceneMessageSearchIndex) messageSearchIndex),
            SearchHighlighterConfiguration.DEFAULT,
            messageIdFactory, storeMailboxManager);

        MailboxSession session = storeMailboxManager.createSystemSession(USERNAME1);
        MailboxPath inboxPath = MailboxPath.inbox(USERNAME1);
        storeMailboxManager.createMailbox(inboxPath, session);
        inboxMessageManager = (StoreMessageManager) storeMailboxManager.getMailbox(inboxPath, session);
    }

    @Override
    public SearchHighlighter testee() {
        return testee;
    }

    @Override
    public MailboxSession session(Username username) {
        return storeMailboxManager.createSystemSession(username);
    }

    @Override
    public MessageManager.AppendResult appendMessage(MessageManager.AppendCommand appendCommand, MailboxSession session) {
        return Throwing.supplier(() -> inboxMessageManager.appendMessage(appendCommand, session)).get();
    }

    @Override
    public MailboxId randomMailboxId(Username username) {
        String random = UUID.randomUUID().toString();
        return Throwing.supplier(() -> storeMailboxManager.createMailbox(MailboxPath.forUser(USERNAME1, random), session(username)).get()).get();
    }

    @Override
    public void verifyMessageWasIndexed(int indexedMessageCount) throws MailboxException {
        assertThat(messageSearchIndex.search(session(USERNAME1), inboxMessageManager.getMailboxEntity(), SearchQuery.of()).toStream().count())
            .isEqualTo(indexedMessageCount);
    }

    @Override
    public void applyRightsCommand(MailboxId mailboxId, Username owner, Username delegated) {
        Mailbox mailbox = inboxMessageManager.getMailboxEntity();
        Throwing.runnable(() -> storeMailboxManager.applyRightsCommand(mailbox.generateAssociatedPath(),
            MailboxACL.command().forUser(delegated).rights(MailboxACL.FULL_RIGHTS).asAddition(),
            session(owner))).run();
    }

    @Test
    void highlightSearchShouldReturnOneSnippetPerMessageWhenMessageIsInSeveralMailboxes() throws Exception {
        MailboxSession session = session(USERNAME1);
        MailboxId archiveId = storeMailboxManager.createMailbox(MailboxPath.forUser(USERNAME1, "Archive"), session).get();

        ComposedMessageId m1 = appendMessage(MessageManager.AppendCommand.from(
                Message.Builder.of()
                    .setTo("to@james.local")
                    .setSubject("Shared plan")
                    .setBody("first", StandardCharsets.UTF_8)),
            session).getId();

        ComposedMessageId m2 = appendMessage(MessageManager.AppendCommand.from(
                Message.Builder.of()
                    .setTo("to@james.local")
                    .setSubject("Shared notes")
                    .setBody("second", StandardCharsets.UTF_8)),
            session).getId();

        storeMailboxManager.copyMessages(MessageRange.one(m1.getUid()), m1.getMailboxId(), archiveId, session);

        MultimailboxesSearchQuery multiMailboxSearch = MultimailboxesSearchQuery.from(SearchQuery.of(SearchQuery.subject("Shared")))
            .inMailboxes(List.of(m1.getMailboxId(), archiveId))
            .build();

        List<SearchSnippet> searchSnippets = Flux.from(testee().highlightSearch(List.of(m1.getMessageId(), m2.getMessageId()), multiMailboxSearch, session))
            .collectList()
            .block();

        assertThat(searchSnippets).extracting(SearchSnippet::messageId)
            .containsExactlyInAnyOrder(m1.getMessageId(), m2.getMessageId());
    }
}
