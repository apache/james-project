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

package org.apache.james.mailbox.cassandra;

import static com.datastax.oss.driver.api.querybuilder.QueryBuilder.selectFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.backends.cassandra.CassandraCluster;
import org.apache.james.backends.cassandra.CassandraClusterExtension;
import org.apache.james.backends.cassandra.init.configuration.CassandraConfiguration;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.BlobStoreCacheCallback;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.cassandra.BlobTables;
import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.events.EventBusTestFixture;
import org.apache.james.events.EventCollector;
import org.apache.james.events.EventListener;
import org.apache.james.events.Group;
import org.apache.james.events.InVMEventBus;
import org.apache.james.events.MemoryEventDeadLetters;
import org.apache.james.events.delivery.InVmEventDelivery;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.cassandra.ids.CassandraMessageId;
import org.apache.james.mailbox.cassandra.mail.CassandraMessageDAOV3;
import org.apache.james.mailbox.cassandra.mail.MailboxAggregateModule;
import org.apache.james.mailbox.events.MailboxEvents.MessageContentDeletionEvent;
import org.apache.james.mailbox.model.FetchGroup;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.MessageResult;
import org.apache.james.mailbox.store.MailboxBlobDeletionMode;
import org.apache.james.mailbox.store.MailboxSessionMapperFactory;
import org.apache.james.mailbox.store.mail.MessageMapper;
import org.apache.james.mailbox.store.mail.model.MailboxMessage;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.util.ClassLoaderUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.reactivestreams.Publisher;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.Iterators;

import reactor.core.publisher.Mono;

class DeleteMessageListenerAsynchronousBlobDeletionTest {
    @RegisterExtension
    static CassandraClusterExtension cassandra = new CassandraClusterExtension(MailboxAggregateModule.MODULE_WITH_QUOTA);

    private CassandraMailboxManager mailboxManager;
    private EventCollector contentDeletionEvents;
    private InVMEventBus contentDeletionEventBus;
    private MailboxSession session;
    private MessageManager inboxManager;
    private MessageManager otherBoxManager;

    @BeforeEach
    void setUp() throws Exception {
        contentDeletionEventBus = spy(new InVMEventBus(new InVmEventDelivery(new RecordingMetricFactory()), EventBusTestFixture.RETRY_BACKOFF_CONFIGURATION, new MemoryEventDeadLetters()));
        contentDeletionEvents = new EventCollector();
        contentDeletionEventBus.register(contentDeletionEvents);
        mailboxManager = CassandraMailboxManagerProvider.provideMailboxManager(cassandra.getCassandraCluster(), contentDeletionEventBus,
            MailboxBlobDeletionMode.ASYNCHRONOUS);

        session = mailboxManager.createSystemSession(Username.of("bob@domain.tld"));
        MailboxId inboxId = mailboxManager.createMailbox(MailboxPath.inbox(session), session).get();
        inboxManager = mailboxManager.getMailbox(inboxId, session);
        MailboxId otherId = mailboxManager.createMailbox(MailboxPath.forUser(session.getUser(), "other"), session).get();
        otherBoxManager = mailboxManager.getMailbox(otherId, session);
    }

    @Test
    void deleteUnreferencedMessageShouldSendASecondEventOnceTheMessageIsDeleted(CassandraCluster cassandraCluster) throws Exception {
        MessageManager.AppendResult appendResult = appendMessage();
        CassandraMessageId messageId = (CassandraMessageId) appendResult.getId().getMessageId();
        Queue<Pair<Boolean, Boolean>> deletedAndStoredWhenHandled = recordContentDeletions(cassandraCluster, messageId);

        inboxManager.delete(ImmutableList.of(appendResult.getId().getUid()), session);

        MessageContentDeletionEvent event = firstContentDeletionEvent();
        assertSoftly(softly -> {
            softly.assertThat(deletedAndStoredWhenHandled).containsExactly(Pair.of(false, true), Pair.of(true, false));
            softly.assertThat(storedBlobIds(cassandraCluster)).containsOnly(event.headerBlobId().get(), event.bodyBlobId());
        });
    }

    @Test
    void deleteMailboxShouldSendASecondEventOnceItsUnreferencedMessagesAreDeleted(CassandraCluster cassandraCluster) throws Exception {
        MessageManager.AppendResult appendResult = appendMessage();
        CassandraMessageId messageId = (CassandraMessageId) appendResult.getId().getMessageId();
        Queue<Pair<Boolean, Boolean>> deletedAndStoredWhenHandled = recordContentDeletions(cassandraCluster, messageId);

        mailboxManager.deleteMailbox(inboxManager.getId(), session);

        MessageContentDeletionEvent event = firstContentDeletionEvent();
        assertSoftly(softly -> {
            softly.assertThat(deletedAndStoredWhenHandled).containsExactly(Pair.of(false, true), Pair.of(true, false));
            softly.assertThat(storedBlobIds(cassandraCluster)).containsOnly(event.headerBlobId().get(), event.bodyBlobId());
        });
    }

    @Test
    void deleteUnreferencedMessageShouldSendTheSecondEventWhenItsFirstDispatchFails() throws Exception {
        doReturn(Mono.error(new RuntimeException("dispatch failed")))
            .doCallRealMethod()
            .when(contentDeletionEventBus)
            .dispatch(argThat(event -> event instanceof MessageContentDeletionEvent contentDeletionEvent && !contentDeletionEvent.hasAdditionalReferences()), anySet());
        MessageManager.AppendResult appendResult = appendMessage();

        inboxManager.delete(ImmutableList.of(appendResult.getId().getUid()), session);

        assertThat(contentDeletionEvents.getEvents())
            .extracting(event -> ((MessageContentDeletionEvent) event).hasAdditionalReferences())
            .containsExactly(true, false);
    }

    @Test
    void deleteReferencedMessageShouldNotSendTheSecondEvent() throws Exception {
        MessageManager.AppendResult appendResult = appendMessage();
        mailboxManager.copyMessages(MessageRange.all(), inboxManager.getId(), otherBoxManager.getId(), session);

        inboxManager.delete(ImmutableList.of(appendResult.getId().getUid()), session);

        assertThat(contentDeletionEvents.getEvents())
            .extracting(Object::getClass)
            .containsExactly(MessageContentDeletionEvent.class);
    }

    @Test
    void copyMadeWhileTheContentDeletionEventIsDispatchedShouldKeepTheMessageAndItsBlobs(CassandraCluster cassandraCluster) throws Exception {
        MessageManager.AppendResult appendResult = appendMessage();
        copyWhileTheFirstContentDeletionEventIsHandled(appendResult.getId().getMessageId());

        inboxManager.delete(ImmutableList.of(appendResult.getId().getUid()), session);

        MessageContentDeletionEvent event = firstContentDeletionEvent();
        String copyContent = fullContentInOtherBox();
        assertSoftly(softly -> {
            softly.assertThat(contentDeletionEvents.getEvents())
                .extracting(Object::getClass)
                .containsExactly(MessageContentDeletionEvent.class);
            softly.assertThat(storedBlobIds(cassandraCluster)).contains(event.headerBlobId().get(), event.bodyBlobId());
            softly.assertThat(copyContent).isEqualTo(new String(emlContent(), StandardCharsets.UTF_8));
        });
    }

    private MessageManager.AppendResult appendMessage() throws Exception {
        return inboxManager.appendMessage(MessageManager.AppendCommand.builder()
            .build(ClassLoaderUtils.getSystemResourceAsByteArray("eml/emailWithOnlyAttachment.eml")), session);
    }

    private byte[] emlContent() {
        return ClassLoaderUtils.getSystemResourceAsByteArray("eml/emailWithOnlyAttachment.eml");
    }

    private MessageContentDeletionEvent firstContentDeletionEvent() {
        return (MessageContentDeletionEvent) Iterables.getFirst(contentDeletionEvents.getEvents(), null);
    }

    private String fullContentInOtherBox() throws Exception {
        MessageResult copy = Iterators.getOnlyElement(otherBoxManager.getMessages(MessageRange.all(), FetchGroup.FULL_CONTENT, session));
        return new String(copy.getFullContent().getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    /**
     * Records, for each content deletion event of the message, whether it says the message is deleted, and whether the
     * message is still stored when the event gets handled.
     */
    private Queue<Pair<Boolean, Boolean>> recordContentDeletions(CassandraCluster cassandraCluster, CassandraMessageId messageId) {
        Queue<Pair<Boolean, Boolean>> deletedAndStoredWhenHandled = new ConcurrentLinkedQueue<>();
        contentDeletionEventBus.register(new ContentDeletionListener(event -> messageDAO(cassandraCluster).retrieveMessage(messageId, MessageMapper.FetchType.METADATA)
            .hasElement()
            .doOnNext(stored -> deletedAndStoredWhenHandled.add(Pair.of(!((MessageContentDeletionEvent) event).hasAdditionalReferences(), stored)))
            .then()));
        return deletedAndStoredWhenHandled;
    }

    /**
     * Copies the message into the other mailbox while the first content deletion event is handled: like a copy that read
     * the message before its expunge, and lands after the first reference check.
     */
    private void copyWhileTheFirstContentDeletionEventIsHandled(MessageId messageId) throws Exception {
        MailboxSessionMapperFactory mapperFactory = mailboxManager.getMapperFactory();
        Mailbox otherMailbox = mapperFactory.getMailboxMapper(session).findMailboxById(otherBoxManager.getId()).block();
        MailboxMessage copy = Iterables.getOnlyElement(mapperFactory.getMessageIdMapper(session)
            .find(ImmutableList.of(messageId), MessageMapper.FetchType.FULL))
            .copy(otherMailbox);
        copy.setUid(mapperFactory.getUidProvider(session).nextUid(otherMailbox));
        copy.setModSeq(mapperFactory.getModSeqProvider(session).nextModSeq(otherMailbox));
        AtomicBoolean copied = new AtomicBoolean(false);

        contentDeletionEventBus.register(new ContentDeletionListener(event -> {
            if (copied.getAndSet(true)) {
                return Mono.empty();
            }
            return mapperFactory.getMessageIdMapper(session).copyInMailboxReactive(copy, otherMailbox);
        }));
    }

    private static class ContentDeletionListenerGroup extends Group {

    }

    private record ContentDeletionListener(Function<Event, Mono<Void>> onEvent) implements EventListener.ReactiveGroupEventListener {
        @Override
        public Group getDefaultGroup() {
            return new ContentDeletionListenerGroup();
        }

        @Override
        public boolean isHandling(Event event) {
            return event instanceof MessageContentDeletionEvent;
        }

        @Override
        public Publisher<Void> reactiveEvent(Event event) {
            return onEvent.apply(event);
        }
    }

    private List<String> storedBlobIds(CassandraCluster cassandraCluster) {
        return cassandraCluster.getConf().execute(selectFrom(BlobTables.DefaultBucketBlobTable.TABLE_NAME).column(BlobTables.DefaultBucketBlobTable.ID).build())
            .all()
            .stream()
            .map(row -> row.getString(BlobTables.DefaultBucketBlobTable.ID))
            .toList();
    }

    private CassandraMessageDAOV3 messageDAO(CassandraCluster cassandraCluster) {
        return new CassandraMessageDAOV3(
            cassandraCluster.getConf(),
            cassandraCluster.getTypesProvider(),
            mock(BlobStore.class),
            mock(BlobStoreDAO.class),
            new PlainBlobId.Factory(),
            CassandraConfiguration.DEFAULT_CONFIGURATION,
            BlobStoreCacheCallback.NOOP);
    }
}
