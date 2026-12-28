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

package org.apache.james.vault;

import static org.apache.james.vault.search.Query.ALL;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Stream;

import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.ObjectNotFoundException;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.events.EventBus;
import org.apache.james.events.EventBusTestFixture;
import org.apache.james.events.EventCollector;
import org.apache.james.events.EventListener;
import org.apache.james.events.Group;
import org.apache.james.events.InVMEventBus;
import org.apache.james.events.MemoryEventDeadLetters;
import org.apache.james.events.delivery.InVmEventDelivery;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.events.MailboxEvents.MessageContentDeletionEvent;
import org.apache.james.mailbox.model.FetchGroup;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.MessageResult;
import org.apache.james.mailbox.store.MailboxSessionMapperFactory;
import org.apache.james.mailbox.store.PreDeletionHooks;
import org.apache.james.mailbox.store.StoreMailboxManager;
import org.apache.james.mailbox.store.StoreMessageIdManager;
import org.apache.james.mailbox.store.mail.MessageMapper;
import org.apache.james.mailbox.store.mail.model.MailboxMessage;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.server.blob.deduplication.BlobStoreFactory;
import org.apache.james.vault.blob.BlobStoreDeletedMessageVault;
import org.apache.james.vault.blob.BucketNameGenerator;
import org.apache.james.vault.memory.metadata.MemoryDeletedMessageMetadataVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;

import com.github.fge.lambdas.Throwing;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.Iterators;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Without deduplication, the mailbox leaves the header and body blobs of a deleted message to the deleted message vault.
 * Messages here are shared and copied across users with the mailbox ACL and copy APIs: every owner who lost the message
 * finds it in their vault, and no blob a mailbox still references is deleted.
 */
public abstract class DeletedMessageVaultWithoutDeduplicationContract {
    private static final Username ALICE = Username.of("alice@domain.tld");
    private static final Username BOB = Username.of("bob@domain.tld");
    private static final String M1 = "Subject: M1\r\nFrom: carol@domain.tld\r\nTo: alice@domain.tld\r\n\r\nbody of M1\r\n";

    private InVMEventBus contentDeletionEventBus;
    private EventCollector contentDeletionEvents;
    private StoreMailboxManager mailboxManager;
    private DeletedMessageVault vault;
    private MailboxSession aliceSession;
    private MailboxSession bobSession;
    private MailboxId aliceMailbox;
    private MailboxId aliceOtherMailbox;
    private MailboxId bobMailbox;

    /**
     * A mailbox manager in ASYNCHRONOUS blob deletion mode, storing blobs without deduplication in {@link #blobStore()},
     * and dispatching its content deletion events on the given event bus.
     */
    protected abstract StoreMailboxManager mailboxManager(EventBus contentDeletionEventBus);

    protected abstract BlobStore blobStore();

    @BeforeEach
    void setUpMailboxesAndVault() throws Exception {
        contentDeletionEventBus = new InVMEventBus(new InVmEventDelivery(new RecordingMetricFactory()), EventBusTestFixture.RETRY_BACKOFF_CONFIGURATION, new MemoryEventDeadLetters());
        contentDeletionEvents = new EventCollector();
        contentDeletionEventBus.register(contentDeletionEvents);
        mailboxManager = mailboxManager(contentDeletionEventBus);

        Clock clock = Clock.systemUTC();
        MemoryBlobStoreDAO vaultBlobStoreDAO = new MemoryBlobStoreDAO();
        PlainBlobId.Factory blobIdFactory = new PlainBlobId.Factory();
        BlobStore vaultBlobStore = BlobStoreFactory.builder()
            .blobStoreDAO(vaultBlobStoreDAO)
            .blobIdFactory(blobIdFactory)
            .defaultBucketName()
            .passthrough();
        vault = new BlobStoreDeletedMessageVault(new RecordingMetricFactory(), new MemoryDeletedMessageMetadataVault(),
            vaultBlobStore, vaultBlobStoreDAO, blobIdFactory, new BucketNameGenerator(clock), clock, VaultConfiguration.ENABLED_DEFAULT);
        StoreMessageIdManager messageIdManager = new StoreMessageIdManager(mailboxManager, mailboxManager.getMapperFactory(),
            mailboxManager.getEventBus(), mailboxManager.getQuotaComponents().getQuotaManager(),
            mailboxManager.getQuotaComponents().getQuotaRootResolver(), PreDeletionHooks.NO_PRE_DELETION_HOOK);
        contentDeletionEventBus.register(new DeletedMessageVaultDeletionListener(new PlainBlobId.Factory(), vault, blobStore(),
            clock, messageIdManager, mailboxManager.getSessionProvider()));

        aliceSession = mailboxManager.createSystemSession(ALICE);
        bobSession = mailboxManager.createSystemSession(BOB);
        aliceMailbox = mailboxManager.createMailbox(MailboxPath.forUser(ALICE, "mbxa"), aliceSession).get();
        aliceOtherMailbox = mailboxManager.createMailbox(MailboxPath.forUser(ALICE, "other"), aliceSession).get();
        bobMailbox = mailboxManager.createMailbox(MailboxPath.forUser(BOB, "mbxb"), bobSession).get();
    }

    @Test
    void shareeWhoLostAccessShouldFindHisDeletedCopyInHisVaultWhileTheOwnerKeepsTheMessage() throws Exception {
        MessageId m1 = bobCopiesM1FromAliceSharedMailbox();
        unshareAliceMailbox();

        deleteAll(bobMailbox, bobSession);

        assertSoftly(softly -> {
            softly.assertThat(vaultMessages(BOB)).containsExactly(m1);
            softly.assertThat(vaultContent(BOB, m1)).isEqualTo(M1);
            softly.assertThat(vaultMessages(ALICE)).isEmpty();
            softly.assertThat(content(aliceMailbox, aliceSession)).isEqualTo(M1);
            softly.assertThat(storedBlobs(m1)).isEqualTo(blobs(m1));
        });
    }

    @Test
    void ownerDeletingTheLastCopyShouldFindItInHerVaultAndItsBlobsShouldBeDeleted() throws Exception {
        MessageId m1 = bobCopiesM1FromAliceSharedMailbox();
        unshareAliceMailbox();
        deleteAll(bobMailbox, bobSession);

        deleteAll(aliceMailbox, aliceSession);

        assertSoftly(softly -> {
            softly.assertThat(vaultMessages(ALICE)).containsExactly(m1);
            softly.assertThat(vaultContent(ALICE, m1)).isEqualTo(M1);
            softly.assertThat(vaultMessages(BOB)).containsExactly(m1);
            softly.assertThat(vaultContent(BOB, m1)).isEqualTo(M1);
            softly.assertThat(storedBlobs(m1)).isEmpty();
        });
    }

    @Test
    void shareeStillHavingAccessShouldNotFindHisDeletedCopyInHisVault() throws Exception {
        MessageId m1 = bobCopiesM1FromAliceSharedMailbox();

        deleteAll(bobMailbox, bobSession);

        assertSoftly(softly -> {
            softly.assertThat(vaultMessages(BOB)).isEmpty();
            softly.assertThat(vaultMessages(ALICE)).isEmpty();
            softly.assertThat(content(aliceMailbox, aliceSession)).isEqualTo(M1);
            softly.assertThat(storedBlobs(m1)).isEqualTo(blobs(m1));
        });
    }

    @Test
    void ownerDeletingFirstShouldFindItInHerVaultWhileTheShareeKeepsHisCopy() throws Exception {
        MessageId m1 = bobCopiesM1FromAliceSharedMailbox();
        unshareAliceMailbox();

        deleteAll(aliceMailbox, aliceSession);

        assertSoftly(softly -> {
            softly.assertThat(vaultMessages(ALICE)).containsExactly(m1);
            softly.assertThat(vaultMessages(BOB)).isEmpty();
            softly.assertThat(content(bobMailbox, bobSession)).isEqualTo(M1);
            softly.assertThat(storedBlobs(m1)).isEqualTo(blobs(m1));
        });
    }

    @Test
    void shareeDeletingTheLastCopyAfterTheOwnerShouldFindItInHisVaultAndItsBlobsShouldBeDeleted() throws Exception {
        MessageId m1 = bobCopiesM1FromAliceSharedMailbox();
        unshareAliceMailbox();
        deleteAll(aliceMailbox, aliceSession);

        deleteAll(bobMailbox, bobSession);

        assertSoftly(softly -> {
            softly.assertThat(vaultMessages(ALICE)).containsExactly(m1);
            softly.assertThat(vaultMessages(BOB)).containsExactly(m1);
            softly.assertThat(vaultContent(BOB, m1)).isEqualTo(M1);
            softly.assertThat(storedBlobs(m1)).isEmpty();
        });
    }

    @Test
    void purgingTheMessageFromTheVaultOfTheOwnerShouldKeepTheCopyOfTheSharee() throws Exception {
        MessageId m1 = bobCopiesM1FromAliceSharedMailbox();
        unshareAliceMailbox();
        deleteAll(aliceMailbox, aliceSession);
        deleteAll(bobMailbox, bobSession);

        Mono.from(vault.delete(ALICE, m1)).block();

        assertSoftly(softly -> {
            softly.assertThat(vaultMessages(ALICE)).isEmpty();
            softly.assertThat(vaultMessages(BOB)).containsExactly(m1);
            softly.assertThat(vaultContent(BOB, m1)).isEqualTo(M1);
        });
    }

    @Test
    void shareeDeletingHisMailboxShouldFindHisCopyInHisVaultWhileTheOwnerKeepsTheMessage() throws Exception {
        MessageId m1 = bobCopiesM1FromAliceSharedMailbox();
        unshareAliceMailbox();

        mailboxManager.deleteMailbox(bobMailbox, bobSession);

        assertSoftly(softly -> {
            softly.assertThat(vaultMessages(BOB)).containsExactly(m1);
            softly.assertThat(content(aliceMailbox, aliceSession)).isEqualTo(M1);
            softly.assertThat(storedBlobs(m1)).isEqualTo(blobs(m1));
        });
    }

    @Test
    void ownerDeletingHerMailboxLastShouldFindItInHerVaultAndItsBlobsShouldBeDeleted() throws Exception {
        MessageId m1 = bobCopiesM1FromAliceSharedMailbox();
        unshareAliceMailbox();
        mailboxManager.deleteMailbox(bobMailbox, bobSession);

        mailboxManager.deleteMailbox(aliceMailbox, aliceSession);

        assertSoftly(softly -> {
            softly.assertThat(vaultMessages(ALICE)).containsExactly(m1);
            softly.assertThat(vaultMessages(BOB)).containsExactly(m1);
            softly.assertThat(storedBlobs(m1)).isEmpty();
        });
    }

    @Test
    void ownerDeletingHerOnlyCopyShouldFindItInHerVaultAndItsBlobsShouldBeDeleted() throws Exception {
        MessageId m1 = appendM1();

        deleteAll(aliceMailbox, aliceSession);

        assertSoftly(softly -> {
            softly.assertThat(vaultMessages(ALICE)).containsExactly(m1);
            softly.assertThat(vaultContent(ALICE, m1)).isEqualTo(M1);
            softly.assertThat(storedBlobs(m1)).isEmpty();
        });
    }

    @Test
    void copyLandingWhileTheDeletionIsDispatchedShouldKeepItsContent() throws Exception {
        MessageId m1 = appendM1();
        copyWhileTheFirstContentDeletionEventIsDispatched(m1, aliceOtherMailbox);

        deleteAll(aliceMailbox, aliceSession);

        assertSoftly(softly -> {
            softly.assertThat(content(aliceOtherMailbox, aliceSession)).isEqualTo(M1);
            softly.assertThat(storedBlobs(m1)).isEqualTo(blobs(m1));
        });
    }

    private MessageId appendM1() throws Exception {
        return mailboxManager.getMailbox(aliceMailbox, aliceSession)
            .appendMessage(MessageManager.AppendCommand.builder().build(M1), aliceSession)
            .getId()
            .getMessageId();
    }

    private MessageId bobCopiesM1FromAliceSharedMailbox() throws Exception {
        MessageId m1 = appendM1();
        mailboxManager.applyRightsCommand(aliceMailbox, MailboxACL.command()
            .forUser(BOB)
            .rights(MailboxACL.Right.Lookup, MailboxACL.Right.Read)
            .asAddition(), aliceSession);
        mailboxManager.copyMessages(MessageRange.all(), aliceMailbox, bobMailbox, bobSession);
        return m1;
    }

    private void unshareAliceMailbox() throws Exception {
        mailboxManager.applyRightsCommand(aliceMailbox, MailboxACL.command()
            .forUser(BOB)
            .rights(MailboxACL.Right.Lookup, MailboxACL.Right.Read)
            .asRemoval(), aliceSession);
    }

    private void deleteAll(MailboxId mailboxId, MailboxSession session) throws Exception {
        MessageManager messageManager = mailboxManager.getMailbox(mailboxId, session);
        List<MessageUid> uids = ImmutableList.copyOf(Iterators.transform(
            messageManager.getMessages(MessageRange.all(), FetchGroup.MINIMAL, session), MessageResult::getUid));
        messageManager.delete(uids, session);
    }

    private String content(MailboxId mailboxId, MailboxSession session) {
        try {
            MessageResult message = Iterators.getOnlyElement(mailboxManager.getMailbox(mailboxId, session)
                .getMessages(MessageRange.all(), FetchGroup.FULL_CONTENT, session));
            return new String(message.getFullContent().getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private List<MessageId> vaultMessages(Username username) {
        return Flux.from(vault.search(username, ALL))
            .map(DeletedMessage::getMessageId)
            .collectList()
            .block();
    }

    private String vaultContent(Username username, MessageId messageId) {
        return Mono.from(vault.loadMimeMessage(username, messageId))
            .map(Throwing.function(mimeMessage -> new String(mimeMessage.readAllBytes(), StandardCharsets.UTF_8)))
            .block();
    }

    /**
     * The header and body blob ids of the message, as its first content deletion event names them.
     */
    private List<String> blobs(MessageId messageId) {
        MessageContentDeletionEvent event = contentDeletionEvents.getEvents().stream()
            .filter(MessageContentDeletionEvent.class::isInstance)
            .map(MessageContentDeletionEvent.class::cast)
            .filter(contentDeletion -> contentDeletion.messageId().equals(messageId))
            .findFirst()
            .orElseThrow();
        return Stream.concat(event.headerBlobId().stream(), Stream.of(event.bodyBlobId())).toList();
    }

    private List<String> storedBlobs(MessageId messageId) {
        return blobs(messageId).stream()
            .filter(this::isStored)
            .toList();
    }

    private boolean isStored(String blobId) {
        BlobStore blobStore = blobStore();
        return Mono.from(blobStore.readBytes(blobStore.getDefaultBucketName(), new PlainBlobId.Factory().parse(blobId)))
            .map(bytes -> true)
            .onErrorResume(ObjectNotFoundException.class, e -> Mono.just(false))
            .block();
    }

    /**
     * Copies the message into the target mailbox while its first content deletion event is dispatched: like a copy that
     * read the message before its expunge, and lands after the first reference check.
     */
    private void copyWhileTheFirstContentDeletionEventIsDispatched(MessageId messageId, MailboxId target) throws Exception {
        MailboxSessionMapperFactory mapperFactory = mailboxManager.getMapperFactory();
        Mailbox targetMailbox = mapperFactory.getMailboxMapper(aliceSession).findMailboxById(target).block();
        MailboxMessage copy = Iterables.getOnlyElement(mapperFactory.getMessageIdMapper(aliceSession)
                .find(ImmutableList.of(messageId), MessageMapper.FetchType.FULL))
            .copy(targetMailbox);
        copy.setUid(mapperFactory.getUidProvider(aliceSession).nextUid(targetMailbox));
        copy.setModSeq(mapperFactory.getModSeqProvider(aliceSession).nextModSeq(targetMailbox));
        AtomicBoolean copied = new AtomicBoolean(false);

        contentDeletionEventBus.register(new CopyListener(event -> {
            if (!(event instanceof MessageContentDeletionEvent) || copied.getAndSet(true)) {
                return Mono.empty();
            }
            return mapperFactory.getMessageIdMapper(aliceSession).copyInMailboxReactive(copy, targetMailbox);
        }));
    }

    private static class CopyListenerGroup extends Group {

    }

    private record CopyListener(Function<Event, Mono<Void>> onEvent) implements EventListener.ReactiveGroupEventListener {
        @Override
        public Group getDefaultGroup() {
            return new CopyListenerGroup();
        }

        @Override
        public Publisher<Void> reactiveEvent(Event event) {
            return onEvent.apply(event);
        }
    }
}
