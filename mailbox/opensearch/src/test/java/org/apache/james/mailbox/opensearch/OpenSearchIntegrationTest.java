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

package org.apache.james.mailbox.opensearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Durations.ONE_HUNDRED_MILLISECONDS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.apache.james.backends.opensearch.DockerOpenSearchExtension;
import org.apache.james.backends.opensearch.IndexName;
import org.apache.james.backends.opensearch.OpenSearchIndexer;
import org.apache.james.backends.opensearch.ReactorOpenSearchClient;
import org.apache.james.backends.opensearch.ReadAliasName;
import org.apache.james.backends.opensearch.WriteAliasName;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MailboxSessionUtil;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.inmemory.InMemoryMessageId;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.ComposedMessageId;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.MultimailboxesSearchQuery;
import org.apache.james.mailbox.model.SearchOptions;
import org.apache.james.mailbox.model.SearchQuery;
import org.apache.james.mailbox.opensearch.events.OpenSearchListeningMessageSearchIndex;
import org.apache.james.mailbox.opensearch.json.MessageToOpenSearchJson;
import org.apache.james.mailbox.opensearch.query.DefaultCriterionConverter;
import org.apache.james.mailbox.opensearch.query.QueryConverter;
import org.apache.james.mailbox.opensearch.search.OpenSearchSearcher;
import org.apache.james.mailbox.store.search.AbstractMessageSearchIndexTest;
import org.apache.james.mailbox.tika.TikaConfiguration;
import org.apache.james.mailbox.tika.TikaExtension;
import org.apache.james.mailbox.tika.TikaHttpClientImpl;
import org.apache.james.mailbox.tika.TikaTextExtractor;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.stream.RawField;
import org.apache.james.util.ClassLoaderUtils;
import org.apache.james.util.streams.Limit;
import org.awaitility.Awaitility;
import org.awaitility.Durations;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.opensearch.client.opensearch._types.query_dsl.MatchAllQuery;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch._types.query_dsl.QueryBuilders;
import org.opensearch.client.opensearch.core.DeleteByQueryRequest;
import org.opensearch.client.opensearch.core.GetRequest;
import org.opensearch.client.opensearch.core.GetResponse;
import org.opensearch.client.opensearch.core.SearchRequest;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

import reactor.core.publisher.Flux;

class OpenSearchIntegrationTest extends AbstractMessageSearchIndexTest {

    private static final ConditionFactory CALMLY_AWAIT = Awaitility
            .with().pollInterval(ONE_HUNDRED_MILLISECONDS)
            .and().pollDelay(ONE_HUNDRED_MILLISECONDS)
            .await();
    static final int SEARCH_SIZE = 1;
    private static final String COMPOSED_ZOE = "Zoé";
    private static final String DECOMPOSED_ZOE = Normalizer.normalize(COMPOSED_ZOE, Normalizer.Form.NFD);
    private final QueryConverter queryConverter = new QueryConverter(new DefaultCriterionConverter(openSearchMailboxConfiguration()));

    @RegisterExtension
    static TikaExtension tika = new TikaExtension();

    @RegisterExtension
    static DockerOpenSearchExtension openSearch = new DockerOpenSearchExtension(DockerOpenSearchExtension.CleanupStrategy.NONE);

    static TikaTextExtractor textExtractor;
    static ReactorOpenSearchClient client;
    private ReadAliasName readAliasName;
    private WriteAliasName writeAliasName;
    private IndexName indexName;

    @BeforeAll
    static void setUpAll() throws Exception {
        client = openSearch.getDockerOpenSearch().clientProvider().get();
        textExtractor = new TikaTextExtractor(new RecordingMetricFactory(),
            new TikaHttpClientImpl(TikaConfiguration.builder()
                .host(tika.getIp())
                .port(tika.getPort())
                .timeoutInMillis(tika.getTimeoutInMillis())
                .build()));
    }

    @AfterAll
    static void tearDown() throws IOException {
        client.close();
    }

    @Override
    protected void awaitMessageCount(List<MailboxId> mailboxIds, SearchQuery query, long messageCount) {
        awaitForOpenSearch(queryConverter.from(mailboxIds, query), messageCount);
    }

    protected OpenSearchMailboxConfiguration openSearchMailboxConfiguration() {
        return OpenSearchMailboxConfiguration.builder()
            .optimiseMoves(false)
            .textFuzzinessSearch(false)
            .build();
    }

    @Override
    protected void initializeMailboxManager() {
        messageIdFactory = new InMemoryMessageId.Factory();

        MailboxIdRoutingKeyFactory routingKeyFactory = new MailboxIdRoutingKeyFactory();

        readAliasName = new ReadAliasName(UUID.randomUUID().toString());
        writeAliasName = new WriteAliasName(UUID.randomUUID().toString());
        indexName = new IndexName(UUID.randomUUID().toString());
        MailboxIndexCreationUtil.prepareClient(
            client, readAliasName, writeAliasName, indexName,
            openSearch.getDockerOpenSearch().configuration(),
            new DefaultMailboxMappingFactory());

        InMemoryIntegrationResources resources = InMemoryIntegrationResources.builder()
            .preProvisionnedFakeAuthenticator()
            .fakeAuthorizator()
            .inVmEventBus()
            .defaultAnnotationLimits()
            .defaultMessageParser()
            .listeningSearchIndex(preInstanciationStage -> new OpenSearchListeningMessageSearchIndex(
                preInstanciationStage.getMapperFactory(),
                ImmutableSet.of(),
                new OpenSearchIndexer(client,
                    writeAliasName),
                new OpenSearchSearcher(client, queryConverter, SEARCH_SIZE,
                    readAliasName, routingKeyFactory),
                new MessageToOpenSearchJson(textExtractor, ZoneId.of("Europe/Paris"), IndexAttachments.YES, IndexHeaders.YES),
                preInstanciationStage.getSessionProvider(), routingKeyFactory, messageIdFactory,
                openSearchMailboxConfiguration(), new RecordingMetricFactory(),
                ImmutableSet.of()))
            .noPreDeletionHooks()
            .storeQuotaManager()
            .build();

        storeMailboxManager = resources.getMailboxManager();
        messageIdManager = resources.getMessageIdManager();
        messageSearchIndex = resources.getSearchIndex();
        eventBus = resources.getEventBus();
    }

    @Override
    protected MessageId initNewBasedMessageId() {
        return InMemoryMessageId.of(100);
    }

    @Override
    protected MessageId initOtherBasedMessageId() {
        return InMemoryMessageId.of(1000);
    }

    @Test
    void internalDateCriteriaShouldSupportJmapReceivedAtBoundaries() throws Exception {
        MailboxId mailboxId = storeMailboxManager.createMailbox(MailboxPath.forUser(USERNAME, "boundaries"), session).get();
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxId, session);
        Instant boundary = Instant.parse("2023-10-15T10:00:00Z");
        List<MessageUid> messageUids = new ArrayList<>();
        for (long offset : new long[]{-1000, -500, 0, 500, 1000}) {
            messageUids.add(messageManager.appendMessage(MessageManager.AppendCommand.builder()
                .withInternalDate(Date.from(boundary.plusMillis(offset)))
                .build(Message.Builder.of().setBody("boundary", StandardCharsets.UTF_8)), session).getId().getUid());
        }
        awaitUntilAsserted(mailboxId, 5);

        SearchQuery.Criterion before = SearchQuery.internalDateBefore(Date.from(boundary), SearchQuery.DateResolution.Second);
        SearchQuery.Criterion after = SearchQuery.or(
            SearchQuery.internalDateAfter(Date.from(boundary), SearchQuery.DateResolution.Second),
            SearchQuery.internalDateOn(Date.from(boundary), SearchQuery.DateResolution.Second));

        assertThat(Flux.from(messageManager.search(SearchQuery.of(before), session)).collectList().block())
            .containsOnly(messageUids.get(0), messageUids.get(1));
        assertThat(Flux.from(messageManager.search(SearchQuery.of(after), session)).collectList().block())
            .containsOnly(messageUids.get(2), messageUids.get(3), messageUids.get(4));
        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.and(after,
            SearchQuery.internalDateBefore(Date.from(boundary.plusSeconds(1)), SearchQuery.DateResolution.Second))), session)).collectList().block())
            .containsOnly(messageUids.get(2), messageUids.get(3));
        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.and(after, before)), session)).collectList().block())
            .isEmpty();
    }

    @Test
    void theDocumentShouldBeReindexWithNewMailboxWhenMoveMessages() throws Exception {
        // Given mailboxA, mailboxB. Add message in mailboxA
        MailboxPath mailboxA = MailboxPath.forUser(USERNAME, "mailboxA");
        MailboxPath mailboxB = MailboxPath.forUser(USERNAME, "mailboxB");
        MailboxId mailboxAId = storeMailboxManager.createMailbox(mailboxA, session).get();
        MailboxId mailboxBId = storeMailboxManager.createMailbox(mailboxB, session).get();

        ComposedMessageId composedMessageId = storeMailboxManager.getMailbox(mailboxAId, session)
            .appendMessage(MessageManager.AppendCommand.from(
                    Message.Builder.of()
                        .setTo("benwa@linagora.com")
                        .setBody(Strings.repeat("append to inbox A", 5000), StandardCharsets.UTF_8)),
                session).getId();

        awaitUntilAsserted(mailboxAId, 1);

        // When moving the message from mailboxA to mailboxB
        storeMailboxManager.moveMessages(MessageRange.from(composedMessageId.getUid()), mailboxAId, mailboxBId, session);

        // Then the message is not anymore when searching with mailboxA, but is in mailboxB
        awaitUntilAsserted(mailboxAId, 0);

        // verify the messageDocumentWasUpdated
        MessageUid bMessageUid = Flux.from(storeMailboxManager.getMailbox(mailboxBId, session).search(SearchQuery.matchAll(), session))
            .next().block();

        ObjectNode updatedDocument = client.get(
                 new GetRequest.Builder()
                    .index(indexName.getValue())
                    .id(mailboxBId.serialize() + ":" + bMessageUid.asLong())
                    .routing(mailboxBId.serialize())
                    .build())
            .filter(GetResponse::found)
            .map(GetResponse::source)
            .block();

        assertThat(updatedDocument).isNotNull();
        assertSoftly(softly -> {
            softly.assertThat(updatedDocument.get("mailboxId").asText()).isEqualTo(mailboxBId.serialize());
            softly.assertThat(updatedDocument.get("uid").asLong()).isEqualTo(bMessageUid.asLong());
        });
    }

    @Test
    void theMessageShouldBeIndexedWhenMoveMessagesButIndexedDocumentNotFound() throws Exception {
        // Given mailboxA, mailboxB. Add message in mailboxA
        MailboxPath mailboxA = MailboxPath.forUser(USERNAME, "mailboxA");
        MailboxPath mailboxB = MailboxPath.forUser(USERNAME, "mailboxB");
        MailboxId mailboxAId = storeMailboxManager.createMailbox(mailboxA, session).get();
        MailboxId mailboxBId = storeMailboxManager.createMailbox(mailboxB, session).get();

        ComposedMessageId composedMessageId = storeMailboxManager.getMailbox(mailboxAId, session)
            .appendMessage(MessageManager.AppendCommand.from(
                    Message.Builder.of()
                        .setTo("benwa@linagora.com")
                        .setBody(Strings.repeat("append to inbox A", 5000), StandardCharsets.UTF_8)),
                session).getId();

        awaitUntilAsserted(mailboxAId, 1);

        // Try to delete the document manually to simulate a not found document.
        client.deleteByQuery(new DeleteByQueryRequest.Builder()
                .index(indexName.getValue())
                .query(new MatchAllQuery.Builder().build().toQuery())
                .build())
            .block();
        awaitUntilAsserted(mailboxAId, 0);

        // When moving the message from mailboxA to mailboxB
        storeMailboxManager.moveMessages(MessageRange.from(composedMessageId.getUid()), mailboxAId, mailboxBId, session);

        // Then the message should be indexed in mailboxB
        awaitUntilAsserted(mailboxBId, 1);
    }

    @Test
    void termsBetweenOpenSearchAndLuceneLimitDueTuNonAsciiCharsShouldBeTruncated() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        String recipient = "benwa@linagora.com";
        ComposedMessageId composedMessageId = messageManager.appendMessage(MessageManager.AppendCommand.from(
            Message.Builder.of()
                .setTo(recipient)
                .setBody(Strings.repeat("0à2345678é", 3200), StandardCharsets.UTF_8)),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, recipient)), session)).toStream())
            .containsExactly(composedMessageId.getUid());
    }

    @Test
    void tooLongTermsShouldNotMakeIndexingFail() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        String recipient = "benwa@linagora.com";
        ComposedMessageId composedMessageId = messageManager.appendMessage(MessageManager.AppendCommand.from(
            Message.Builder.of()
                .setTo(recipient)
                .setBody(Strings.repeat("0123456789", 3300), StandardCharsets.UTF_8)),
            session).getId();

        CALMLY_AWAIT.atMost(Durations.TEN_SECONDS)
            .untilAsserted(() -> assertThat(client.search(
                    new SearchRequest.Builder()
                        .index(indexName.getValue())
                        .query(QueryBuilders.matchAll().build().toQuery())
                        .build())
                .block()
                .hits().total().value()).isEqualTo(14));

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, recipient)), session)).toStream())
            .containsExactly(composedMessageId.getUid());
    }

    @Test
    void tooLongSubjectShouldNotMakeIndexingFail() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        String recipient = "benwa@linagora.com";
        ComposedMessageId composedMessageId = messageManager.appendMessage(MessageManager.AppendCommand.from(
                Message.Builder.of()
                    .setTo(recipient)
                    // 35.000 bytes: over the 32.766 bytes Lucene limit for a raw indexed term, thus exercising
                    // subject truncation, while the resulting encoded header stays below the 65.536 bytes
                    // header length limit MIME4J enforces.
                    .setSubject(Strings.repeat("0123456789", 3500))
                    .setBody("0123456789", StandardCharsets.UTF_8)),
            session).getId();

        CALMLY_AWAIT.atMost(Durations.TEN_SECONDS)
            .untilAsserted(() -> assertThat(client.search(
                    new SearchRequest.Builder()
                        .index(indexName.getValue())
                        .query(QueryBuilders.matchAll().build().toQuery())
                        .build())
                .block()
                .hits().total().value()).isEqualTo(14));

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, recipient)), session)).toStream())
            .containsExactly(composedMessageId.getUid());
    }

    @Test
    void fieldsExceedingLuceneLimitShouldNotBeIgnored() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        String recipient = "benwa@linagora.com";
        ComposedMessageId composedMessageId = messageManager.appendMessage(MessageManager.AppendCommand.from(
            Message.Builder.of()
                .setTo(recipient)
                .setBody(Strings.repeat("0123456789 ", 5000), StandardCharsets.UTF_8)),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.bodyContains("0123456789")), session)).toStream())
            .containsExactly(composedMessageId.getUid());
    }

    @Test
    void fieldsWithTooLongTermShouldStillBeIndexed() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        String recipient = "benwa@linagora.com";
        ComposedMessageId composedMessageId = messageManager.appendMessage(MessageManager.AppendCommand.from(
            Message.Builder.of()
                .setTo(recipient)
                .setBody(Strings.repeat("0123456789 ", 5000) + " matchMe", StandardCharsets.UTF_8)),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.bodyContains("matchMe")), session)).toStream())
            .containsExactly(composedMessageId.getUid());
    }

    @Test
    void reasonableLongTermShouldNotBeIgnored() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        String recipient = "benwa@linagora.com";
        String reasonableLongTerm = "dichlorodiphényltrichloroéthane";
        ComposedMessageId composedMessageId = messageManager.appendMessage(MessageManager.AppendCommand.from(
            Message.Builder.of()
                .setTo(recipient)
                .setBody(reasonableLongTerm, StandardCharsets.UTF_8)),
            session).getId();

        awaitMessageCount(ImmutableList.of(), SearchQuery.matchAll(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.bodyContains(reasonableLongTerm)), session)).toStream())
            .containsExactly(composedMessageId.getUid());
    }

    @Test
    void headerSearchShouldIncludeMessageWhenDifferentTypesOnAnIndexedField() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId customDateHeaderMessageId = messageManager.appendMessage(
            MessageManager.AppendCommand.builder()
                .build(ClassLoaderUtils.getSystemResourceAsSharedStream("eml/mailCustomDateHeader.eml")),
            session).getId();

        ComposedMessageId customStringHeaderMessageId = messageManager.appendMessage(
            MessageManager.AppendCommand.builder()
                .build(ClassLoaderUtils.getSystemResourceAsSharedStream("eml/mailCustomStringHeader.eml")),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.headerExists("Custom-header")), session)).toStream())
            .containsExactly(customDateHeaderMessageId.getUid(), customStringHeaderMessageId.getUid());
    }

    @Test
    void messageShouldStillBeIndexedEvenAfterOneFieldFailsIndexation() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        messageManager.appendMessage(
            MessageManager.AppendCommand.builder()
                .build(ClassLoaderUtils.getSystemResourceAsSharedStream("eml/mailCustomDateHeader.eml")),
            session);

        ComposedMessageId customStringHeaderMessageId = messageManager.appendMessage(
            MessageManager.AppendCommand.builder()
                .build(ClassLoaderUtils.getSystemResourceAsSharedStream("eml/mailCustomStringHeader.eml")),
            session).getId();

        openSearch.awaitForOpenSearch();

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.all()), session)).toStream())
            .contains(customStringHeaderMessageId.getUid());
    }

    @Test
    void addressMatchesShouldBeExact() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        Message.Builder messageBuilder = Message.Builder
            .of()
            .setSubject("test")
            .setBody("testmail", StandardCharsets.UTF_8);

        ComposedMessageId messageId1 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                messageBuilder
                    .addField(new RawField("To", "alice@domain.tld"))
                    .build()),
            session).getId();

        ComposedMessageId messageId2 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                messageBuilder
                    .addField(new RawField("To", "bob@other.tld"))
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "bob@other.tld")), session)).toStream())
            .containsOnly(messageId2.getUid());
    }

    @Test
    void addressMatchesShouldMatchDomainPart() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        Message.Builder messageBuilder = Message.Builder
            .of()
            .setSubject("test")
            .setBody("testmail", StandardCharsets.UTF_8);

        ComposedMessageId messageId1 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                messageBuilder
                    .addField(new RawField("To", "alice@domain.tld"))
                    .build()),
            session).getId();

        ComposedMessageId messageId2 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                messageBuilder
                    .addField(new RawField("To", "bob@other.tld"))
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);
        Thread.sleep(500);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "other")), session)).toStream())
            .containsOnly(messageId2.getUid());
    }

    @Test
    void addressShouldNotMatchOtherAddressesOfTheSameDomainWhenTheDomainHasNoKnownTld() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder.of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("From", "alice@domain.local"))
                    .build()),
            session);
        ComposedMessageId bobMessageId = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder.of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("From", "bob@domain.local"))
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.From, "bob@domain.local")), session)).toStream())
            .containsOnly(bobMessageId.getUid());
    }

    @ParameterizedTest
    @ValueSource(strings = {"42 domain", "42@domain.tld", "mail@mail.domain.tld", "mail3.domain.tld"})
    void addressShouldNotMatchWhenTheDomainMissesAWordOfTheValue(String address) throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder.of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("From", "noreply@mail.domain.tld"))
                    .build()),
            session);

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.From, address)), session)).toStream())
            .isEmpty();
    }

    @Test
    void addressShouldMatchEveryWordOfADisplayName() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId johnSmithMessageId = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder.of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("From", "John Smith <john.smith@domain.tld>"))
                    .build()),
            session).getId();
        messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder.of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("From", "John Doe <john.doe@domain.tld>"))
                    .build()),
            session);

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.From, "John Smith")), session)).toStream())
            .containsOnly(johnSmithMessageId.getUid());
    }

    @Test
    void headerContainsShouldNotMatchOtherAddressesOfTheSameDomain() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder.of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("From", "alice@domain.local"))
                    .build()),
            session);

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.headerContains("From", "carol@domain.local")), session)).toStream())
            .isEmpty();
    }

    @Test
    void headerContainsShouldMatchEveryWordOfTheValue() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder.of()
                    .setSubject("a1-xyz")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .build()),
            session);
        ComposedMessageId b2MessageId = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder.of()
                    .setSubject("b2-xyz")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.headerContains("Subject", "b2-xyz")), session)).toStream())
            .containsOnly(b2MessageId.getUid());
    }

    @Test
    void multiMailboxSearchShouldBeSupportedWhenUsersHaveManyMailboxes() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        Message.Builder messageBuilder = Message.Builder
            .of()
            .setSubject("test")
            .setBody("testmail", StandardCharsets.UTF_8);

        ComposedMessageId messageId1 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                messageBuilder
                    .addField(new RawField("To", "alice@domain.tld"))
                    .build()),
            session).getId();

        ComposedMessageId messageId2 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                messageBuilder
                    .addField(new RawField("To", "bob@other.tld"))
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);
        Thread.sleep(500);

        Flux.range(0, 1050)
            .concatMap(i -> storeMailboxManager.createMailboxReactive(MailboxPath.forUser(USERNAME, "box" + i), session))
            .blockLast();

        MultimailboxesSearchQuery query = MultimailboxesSearchQuery.from(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "other"))).build();
        assertThat(Flux.from(storeMailboxManager.search(query, session, SearchOptions.limit(Limit.limit(10)))).collectList().block())
            .containsOnly(messageId2.getMessageId());
    }

    @Test
    void shouldMatchFileExtension() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("To", "alice@domain.tld"))
                    .build()),
            session).getId();

        ComposedMessageId messageId2 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder()
                .build(ClassLoaderUtils.getSystemResourceAsSharedStream("eml/attachments-filename-in-content-type.eml")),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);
        Thread.sleep(500);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.mailContains("txt")), session)).toStream())
            .containsOnly(messageId2.getUid());
    }

    @Disabled("MAILBOX-403 Relaxed the matching constraints for email addresses in text bodies to reduce OpenSearch disk space usage")
    @Test
    public void textShouldNotMatchOtherAddressesOfTheSameDomain() {

    }

    @Test
    void localPartShouldBeMatchedWhenHyphen() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId1 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("To", "alice-test@domain.tld"))
                    .build()),
            session).getId();

        ComposedMessageId messageId2 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("To", "bob@other.tld"))
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "alice-test")), session)).toStream())
            .containsOnly(messageId1.getUid());
    }

    @Test
    void addressShouldBeMatchedWhenHyphen() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId1 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("To", "alice-test@domain.tld"))
                    .build()),
            session).getId();

        ComposedMessageId messageId2 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("To", "bob@other.tld"))
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "alice-test@domain.tld")), session)).toStream())
            .containsOnly(messageId1.getUid());

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "alice-test")), session)).toStream())
            .containsOnly(messageId1.getUid());

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "alice")), session)).toStream())
            .containsOnly(messageId1.getUid());
    }

    @Test
    void addressShouldBeMatchedOnSubLocalParts() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId1 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("To", "alice.test@domain.tld"))
                    .build()),
            session).getId();

        ComposedMessageId messageId2 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("To", "bob@other.tld"))
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "alice.test@domain.tld")), session)).toStream())
            .containsOnly(messageId1.getUid());

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "alice.test")), session)).toStream())
            .containsOnly(messageId1.getUid());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "example.com",
        "nas-backup.example.com",
        "[nas-backup.example.com]",
        "nas",
        "backup",
    })
    void mailingListPrefixShouldBePreservedInSearch(String subject) throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId1 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .setSubject("[nas-backup.example.com] Backup completed successfully")
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.subject(subject)), session)).toStream())
            .containsOnly(messageId1.getUid());
    }


    @Test
    void searchDomainInSubject() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId1 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .setSubject("Renew SSL certificate linagora.com")
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.subject("certificate")), session)).toStream())
            .containsOnly(messageId1.getUid());
        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.subject("Renew")), session)).toStream())
            .containsOnly(messageId1.getUid());
        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.subject("linagora.com")), session)).toStream())
            .containsOnly(messageId1.getUid());
    }

    @Test
    void domainPartShouldBeMatchedWhenHyphen() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId1 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("To", "alice@domain-test.tld"))
                    .build()),
            session).getId();

        ComposedMessageId messageId2 = messageManager.appendMessage(
            MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("test")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("To", "bob@other.tld"))
                    .build()),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 15);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "domain-test.tld")), session)).toStream())
            .containsOnly(messageId1.getUid());
        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.To, "domain-test")), session)).toStream())
            .containsOnly(messageId1.getUid());
    }
    
    @Test
    void shouldSortOnBaseSubject() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, "def");
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        storeMailboxManager.createMailbox(mailboxPath, session);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId1 = messageManager.appendMessage(messageWithSubject("abc"), session).getId();
        ComposedMessageId messageId2 = messageManager.appendMessage(messageWithSubject("Re: abd"), session).getId();
        ComposedMessageId messageId3 = messageManager.appendMessage(messageWithSubject("Fwd: abe"), session).getId();
        ComposedMessageId messageId4 = messageManager.appendMessage(messageWithSubject("bbc"), session).getId();
        ComposedMessageId messageId5 = messageManager.appendMessage(messageWithSubject("bBc"), session).getId();
        ComposedMessageId messageId6 = messageManager.appendMessage(messageWithSubject("def"), session).getId();
        ComposedMessageId messageId7 = messageManager.appendMessage(messageWithSubject("ABC"), session).getId();

        openSearch.awaitForOpenSearch();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 20);

        assertThat(Flux.from(
            messageManager.search(SearchQuery.allSortedWith(new SearchQuery.Sort(SearchQuery.Sort.SortClause.BaseSubject)), session)).toStream())
            .containsExactly(messageId1.getUid(),
                messageId7.getUid(),
                messageId2.getUid(),
                messageId3.getUid(),
                messageId4.getUid(),
                messageId5.getUid(),
                messageId6.getUid());
    }

    static Stream<Arguments> unicodeForms() {
        return Stream.of(
            Arguments.of(COMPOSED_ZOE, COMPOSED_ZOE),
            Arguments.of(COMPOSED_ZOE, DECOMPOSED_ZOE),
            Arguments.of(DECOMPOSED_ZOE, COMPOSED_ZOE),
            Arguments.of(DECOMPOSED_ZOE, DECOMPOSED_ZOE));
    }

    @ParameterizedTest
    @MethodSource("unicodeForms")
    void subjectSearchShouldMatchWhateverTheUnicodeForm(String indexed, String searched) throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId = messageManager.appendMessage(messageWithSubject("Lunch with " + indexed + " Martin"), session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.subject(searched)), session)).toStream())
            .containsOnly(messageId.getUid());
    }

    @ParameterizedTest
    @MethodSource("unicodeForms")
    void textSearchShouldMatchBodyWhateverTheUnicodeForm(String indexed, String searched) throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId = messageManager.appendMessage(MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("Lunch")
                    .setBody(indexed + " Martin says hello.", StandardCharsets.UTF_8)),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.mailContains(searched)), session)).toStream())
            .containsOnly(messageId.getUid());
    }

    @ParameterizedTest
    @MethodSource("unicodeForms")
    void fromSearchShouldMatchWhateverTheUnicodeForm(String indexed, String searched) throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId = messageManager.appendMessage(MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("Lunch")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("From", indexed + " Martin <zoe@domain.tld>"))),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.address(SearchQuery.AddressType.From, searched)), session)).toStream())
            .containsOnly(messageId.getUid());
    }

    @ParameterizedTest
    @MethodSource("unicodeForms")
    void headerSearchShouldMatchWhateverTheUnicodeForm(String indexed, String searched) throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, INBOX);
        MailboxSession session = MailboxSessionUtil.create(USERNAME);
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxPath, session);

        ComposedMessageId messageId = messageManager.appendMessage(MessageManager.AppendCommand.builder().build(
                Message.Builder
                    .of()
                    .setSubject("Lunch")
                    .setBody("testmail", StandardCharsets.UTF_8)
                    .addField(new RawField("X-Guest", indexed + " Martin"))),
            session).getId();

        awaitForOpenSearch(QueryBuilders.matchAll().build().toQuery(), 14);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.headerContains("X-Guest", searched)), session)).toStream())
            .containsOnly(messageId.getUid());
    }

    private static MessageManager.AppendCommand messageWithSubject(String subject) throws IOException {
        return MessageManager.AppendCommand.builder().build(
            Message.Builder
                .of()
                .setBody("testmail", StandardCharsets.UTF_8)
                .addField(new RawField("Subject", subject)));
    }

    protected void awaitForOpenSearch(Query query, long totalHits) {
        CALMLY_AWAIT.atMost(Durations.TEN_SECONDS)
                .untilAsserted(() -> assertThat(client.search(
                        new SearchRequest.Builder()
                            .index(indexName.getValue())
                            .query(query)
                            .build())
                        .block()
                        .hits().total().value()).isEqualTo(totalHits));
    }

    private void awaitUntilAsserted(MailboxId mailboxId, long expectedCountResult) {
        CALMLY_AWAIT.atMost(Durations.TEN_SECONDS)
            .untilAsserted(() -> assertThat(messageSearchIndex.search(session, List.of(mailboxId), SearchQuery.matchAll(), SearchOptions.limit(Limit.limit(100))).toStream().count())
                .isEqualTo(expectedCountResult));
    }

    @Test
    void uidSearchShouldSupportMoreThan1024IndividualUids() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(USERNAME, "largeUidMailbox");
        MailboxId mailboxId = storeMailboxManager.createMailbox(mailboxPath, session).get();
        MessageManager messageManager = storeMailboxManager.getMailbox(mailboxId, session);

        int messageCount = 1100;
        ImmutableList.Builder<MessageUid> uidBuilder = ImmutableList.builder();
        for (int i = 0; i < messageCount; i++) {
            ComposedMessageId id = messageManager.appendMessage(
                MessageManager.AppendCommand.from(
                    Message.Builder.of().setBody("message " + i, StandardCharsets.UTF_8)), session).getId();
            uidBuilder.add(id.getUid());
        }
        List<MessageUid> appendedUids = uidBuilder.build();

        awaitMessageCount(List.of(mailboxId), SearchQuery.matchAll(), messageCount);

        SearchQuery.UidRange[] ranges = appendedUids.stream()
            .map(uid -> new SearchQuery.UidRange(uid, uid))
            .toArray(SearchQuery.UidRange[]::new);

        assertThat(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.uid(ranges)), session)).toStream())
            .hasSize(messageCount);
    }

    @Override
    protected boolean supportsCollapseThreads() {
        return true;
    }
}