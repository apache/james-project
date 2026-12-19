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

package org.apache.james.mailbox.postgres;

import static org.apache.james.mailbox.postgres.PostgresMailboxManagerProvider.BLOB_ID_FACTORY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.backends.postgres.PostgresExtension;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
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
import org.apache.james.mailbox.StringBackedAttachmentIdFactory;
import org.apache.james.mailbox.acl.UnionMailboxACLResolver;
import org.apache.james.mailbox.events.MailboxEvents.MessageContentDeletionEvent;
import org.apache.james.mailbox.model.FetchGroup;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.MessageResult;
import org.apache.james.mailbox.postgres.mail.dao.PostgresMessageDAO;
import org.apache.james.mailbox.postgres.mail.dao.PostgresThreadDAO;
import org.apache.james.mailbox.store.MailboxBlobDeletionMode;
import org.apache.james.mailbox.store.MailboxSessionMapperFactory;
import org.apache.james.mailbox.store.PreDeletionHooks;
import org.apache.james.mailbox.store.SessionProviderImpl;
import org.apache.james.mailbox.store.StoreMailboxAnnotationManager;
import org.apache.james.mailbox.store.StoreRightManager;
import org.apache.james.mailbox.store.extractor.DefaultTextExtractor;
import org.apache.james.mailbox.store.mail.AttachmentIdAssignationStrategy;
import org.apache.james.mailbox.store.mail.MessageMapper;
import org.apache.james.mailbox.store.mail.model.MailboxMessage;
import org.apache.james.mailbox.store.mail.model.impl.MessageParserImpl;
import org.apache.james.mailbox.store.quota.QuotaComponents;
import org.apache.james.mailbox.store.search.SimpleMessageSearchIndex;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.server.blob.deduplication.PassThroughBlobStore;
import org.apache.james.util.ClassLoaderUtils;
import org.apache.james.utils.UpdatableTickingClock;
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
    static PostgresExtension postgresExtension = PostgresExtension.withoutRowLevelSecurity(PostgresMailboxAggregateDataDefinition.MODULE);

    private PostgresMailboxManager mailboxManager;
    private BlobStore blobStore;
    private EventCollector contentDeletionEvents;
    private InVMEventBus contentDeletionEventBus;
    private MailboxSession session;
    private MessageManager inboxManager;
    private MessageManager otherBoxManager;

    @BeforeEach
    void setUp() throws Exception {
        blobStore = new PassThroughBlobStore(new MemoryBlobStoreDAO(), BucketName.DEFAULT, BLOB_ID_FACTORY);
        PostgresMailboxSessionMapperFactory mapperFactory = new PostgresMailboxSessionMapperFactory(
            postgresExtension.getExecutorFactory(),
            Clock.systemUTC(),
            blobStore,
            BLOB_ID_FACTORY,
            postgresExtension.getPostgresConfiguration(),
            new AttachmentIdAssignationStrategy.Default(new StringBackedAttachmentIdFactory()));

        InVMEventBus eventBus = new InVMEventBus(new InVmEventDelivery(new RecordingMetricFactory()), EventBusTestFixture.RETRY_BACKOFF_CONFIGURATION, new MemoryEventDeadLetters());
        contentDeletionEventBus = spy(new InVMEventBus(new InVmEventDelivery(new RecordingMetricFactory()), EventBusTestFixture.RETRY_BACKOFF_CONFIGURATION, new MemoryEventDeadLetters()));
        contentDeletionEvents = new EventCollector();
        contentDeletionEventBus.register(contentDeletionEvents);

        StoreRightManager storeRightManager = new StoreRightManager(mapperFactory, new UnionMailboxACLResolver(), eventBus);
        SessionProviderImpl sessionProvider = new SessionProviderImpl(null, null);
        eventBus.register(mapperFactory.deleteMessageListener(contentDeletionEventBus, MailboxBlobDeletionMode.ASYNCHRONOUS));

        mailboxManager = new PostgresMailboxManager(mapperFactory, sessionProvider,
            new MessageParserImpl(), new PostgresMessageId.Factory(),
            eventBus, new StoreMailboxAnnotationManager(mapperFactory, storeRightManager, 3, 30),
            storeRightManager, QuotaComponents.disabled(sessionProvider, mapperFactory),
            new SimpleMessageSearchIndex(mapperFactory, mapperFactory, new DefaultTextExtractor(), null),
            new PostgresThreadIdGuessingAlgorithm(new PostgresThreadDAO.Factory(postgresExtension.getExecutorFactory())),
            PreDeletionHooks.NO_PRE_DELETION_HOOK, new UpdatableTickingClock(Instant.now()));

        session = mailboxManager.createSystemSession(Username.of("bob@domain.tld"));
        MailboxId inboxId = mailboxManager.createMailbox(MailboxPath.inbox(session), session).get();
        inboxManager = mailboxManager.getMailbox(inboxId, session);
        MailboxId otherId = mailboxManager.createMailbox(MailboxPath.forUser(session.getUser(), "other"), session).get();
        otherBoxManager = mailboxManager.getMailbox(otherId, session);
    }

    @Test
    void deleteUnreferencedMessageShouldSendASecondEventOnceTheMessageIsDeleted() throws Exception {
        MessageManager.AppendResult appendResult = appendMessage();
        PostgresMessageId messageId = (PostgresMessageId) appendResult.getId().getMessageId();
        Queue<Pair<Boolean, Boolean>> deletedAndStoredWhenHandled = recordContentDeletions(messageId);

        inboxManager.delete(ImmutableList.of(appendResult.getId().getUid()), session);

        assertSoftly(softly -> {
            softly.assertThat(deletedAndStoredWhenHandled).containsExactly(Pair.of(false, true), Pair.of(true, false));
            softly.assertThat(blobStore.read(blobStore.getDefaultBucketName(), BLOB_ID_FACTORY.parse(firstContentDeletionEvent().bodyBlobId()))).isNotNull();
        });
    }

    @Test
    void deleteMailboxShouldSendASecondEventOnceItsUnreferencedMessagesAreDeleted() throws Exception {
        MessageManager.AppendResult appendResult = appendMessage();
        PostgresMessageId messageId = (PostgresMessageId) appendResult.getId().getMessageId();
        Queue<Pair<Boolean, Boolean>> deletedAndStoredWhenHandled = recordContentDeletions(messageId);

        mailboxManager.deleteMailbox(inboxManager.getId(), session);

        assertSoftly(softly -> {
            softly.assertThat(deletedAndStoredWhenHandled).containsExactly(Pair.of(false, true), Pair.of(true, false));
            softly.assertThat(blobStore.read(blobStore.getDefaultBucketName(), BLOB_ID_FACTORY.parse(firstContentDeletionEvent().bodyBlobId()))).isNotNull();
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
    void copyMadeWhileTheContentDeletionEventIsDispatchedShouldKeepTheMessageAndItsBlobs() throws Exception {
        MessageManager.AppendResult appendResult = appendMessage();
        MessageId messageId = appendResult.getId().getMessageId();
        copyWhileTheFirstContentDeletionEventIsHandled(messageId);

        inboxManager.delete(ImmutableList.of(appendResult.getId().getUid()), session);

        String copyContent = fullContentInOtherBox();
        assertSoftly(softly -> {
            softly.assertThat(contentDeletionEvents.getEvents())
                .extracting(Object::getClass)
                .containsExactly(MessageContentDeletionEvent.class);
            softly.assertThat(blobStore.read(blobStore.getDefaultBucketName(), BLOB_ID_FACTORY.parse(firstContentDeletionEvent().bodyBlobId()))).isNotNull();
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
    private Queue<Pair<Boolean, Boolean>> recordContentDeletions(PostgresMessageId messageId) {
        Queue<Pair<Boolean, Boolean>> deletedAndStoredWhenHandled = new ConcurrentLinkedQueue<>();
        contentDeletionEventBus.register(new ContentDeletionListener(event -> postgresMessageDAO().retrieveMessage(messageId).hasElement()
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

    private PostgresMessageDAO postgresMessageDAO() {
        return new PostgresMessageDAO(postgresExtension.getDefaultPostgresExecutor(), BLOB_ID_FACTORY);
    }
}
