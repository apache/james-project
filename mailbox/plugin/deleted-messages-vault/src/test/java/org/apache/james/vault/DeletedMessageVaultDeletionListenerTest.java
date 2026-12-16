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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import jakarta.mail.Flags;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.ObjectNotFoundException;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageIdManager;
import org.apache.james.mailbox.SessionProvider;
import org.apache.james.mailbox.events.MailboxEvents.MessageContentDeletionEvent;
import org.apache.james.mailbox.inmemory.InMemoryId;
import org.apache.james.mailbox.inmemory.InMemoryMessageId;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.store.MailboxBlobDeletionMode;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.server.blob.deduplication.BlobStoreFactory;
import org.apache.james.vault.blob.BlobStoreDeletedMessageVault;
import org.apache.james.vault.blob.BucketNameGenerator;
import org.apache.james.vault.memory.metadata.MemoryDeletedMessageMetadataVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableSet;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class DeletedMessageVaultDeletionListenerTest {
    private static final Username BOB = Username.of("bob@domain.tld");
    private static final MessageId MESSAGE_ID = InMemoryMessageId.of(42);
    private static final String HEADER = "Subject: hello\r\nFrom: alice@domain.tld\r\nTo: bob@domain.tld\r\n\r\n";
    private static final String BODY = "body of the message\r\n";
    private static final boolean MESSAGE_DELETED = true;
    private static final boolean NOT_DELETED_YET = false;

    private final PlainBlobId.Factory blobIdFactory = new PlainBlobId.Factory();
    private BlobStore blobStore;
    private DeletedMessageVault vault;
    private MessageIdManager messageIdManager;
    private BlobId headerBlobId;
    private BlobId bodyBlobId;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.systemUTC();
        MemoryBlobStoreDAO blobStoreDAO = new MemoryBlobStoreDAO();
        blobStore = BlobStoreFactory.builder()
            .blobStoreDAO(blobStoreDAO)
            .blobIdFactory(blobIdFactory)
            .defaultBucketName()
            .passthrough();
        vault = new BlobStoreDeletedMessageVault(new RecordingMetricFactory(), new MemoryDeletedMessageMetadataVault(),
            blobStore, blobStoreDAO, new BucketNameGenerator(clock), clock, VaultConfiguration.ENABLED_DEFAULT);
        messageIdManager = mock(MessageIdManager.class);
        lostAccess();

        headerBlobId = Mono.from(blobStore.save(blobStore.getDefaultBucketName(), HEADER.getBytes(StandardCharsets.UTF_8), BlobStore.StoragePolicy.LOW_COST)).block();
        bodyBlobId = Mono.from(blobStore.save(blobStore.getDefaultBucketName(), BODY.getBytes(StandardCharsets.UTF_8), BlobStore.StoragePolicy.LOW_COST)).block();
    }

    @Test
    void deletedMessageShouldCopyTheMessageThenDeleteItsBlobs() {
        handle(listener(vault), event(MESSAGE_DELETED));

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(headerBlobId)).isFalse();
        assertThat(exists(bodyBlobId)).isFalse();
    }

    @Test
    void deletedMessageShouldKeepTheBlobsWhenTheMailboxDeletesThem() {
        handle(listener(vault, MailboxBlobDeletionMode.SYNCHRONOUS), event(MESSAGE_DELETED));

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(headerBlobId)).isTrue();
        assertThat(exists(bodyBlobId)).isTrue();
    }

    @Test
    void messageNotDeletedYetShouldKeepTheBlobs() {
        handle(listener(vault), event(NOT_DELETED_YET));

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(headerBlobId)).isTrue();
        assertThat(exists(bodyBlobId)).isTrue();
    }

    @Test
    void deletedMessageShouldDeleteTheBlobsWhenTheMessageIsStillAccessible() {
        when(messageIdManager.accessibleMessagesReactive(any(), any())).thenReturn(Mono.just(ImmutableSet.of(MESSAGE_ID)));

        handle(listener(vault), event(MESSAGE_DELETED));

        assertThat(vaultMessages()).isEmpty();
        assertThat(exists(headerBlobId)).isFalse();
        assertThat(exists(bodyBlobId)).isFalse();
    }

    @Test
    void deletedMessageShouldSucceedWhenTheBlobsAreAlreadyDeleted() {
        deleteBlobs();

        handle(listener(vault), event(MESSAGE_DELETED));

        assertThat(vaultMessages()).isEmpty();
    }

    @Test
    void messageNotDeletedYetShouldSucceedWhenTheBlobsAreAlreadyDeleted() {
        deleteBlobs();

        handle(listener(vault), event(NOT_DELETED_YET));

        assertThat(vaultMessages()).isEmpty();
    }

    @Test
    void missingBlobsShouldFailWhenTheMailboxDeletesThem() {
        deleteBlobs();

        assertThatThrownBy(() -> handle(listener(vault, MailboxBlobDeletionMode.SYNCHRONOUS), event(NOT_DELETED_YET)))
            .isInstanceOf(ObjectNotFoundException.class);
    }

    @Test
    void bothEventsOfADeletedMessageShouldCopyItOnce() {
        DeletedMessageVault spiedVault = spy(vault);
        DeletedMessageVaultDeletionListener listener = listener(spiedVault);

        handle(listener, event(NOT_DELETED_YET));
        handle(listener, event(MESSAGE_DELETED));

        verify(spiedVault, times(1)).append(any(), any());
        assertThat(exists(headerBlobId)).isFalse();
        assertThat(exists(bodyBlobId)).isFalse();
    }

    @Test
    void firstEventHandledAfterTheDeletedEventShouldNotCopyAgain() {
        DeletedMessageVault spiedVault = spy(vault);
        DeletedMessageVaultDeletionListener listener = listener(spiedVault);

        handle(listener, event(MESSAGE_DELETED));
        handle(listener, event(NOT_DELETED_YET));

        verify(spiedVault, times(1)).append(any(), any());
        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
    }

    @Test
    void deletedMessageShouldKeepTheBlobsWhenTheCopyFails() {
        DeletedMessageVault failingVault = mock(DeletedMessageVault.class);
        when(failingVault.append(any(), any())).thenReturn(Mono.error(new RuntimeException("vault failure")));

        assertThatThrownBy(() -> handle(listener(failingVault), event(MESSAGE_DELETED)))
            .isInstanceOf(RuntimeException.class);

        assertThat(exists(headerBlobId)).isTrue();
        assertThat(exists(bodyBlobId)).isTrue();
    }

    @Test
    void deletedMessageShouldBeIdempotent() {
        DeletedMessageVaultDeletionListener listener = listener(vault);

        handle(listener, event(MESSAGE_DELETED));
        handle(listener, event(MESSAGE_DELETED));

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(bodyBlobId)).isFalse();
    }

    @Test
    void deletedMessageShouldDeleteTheBodyBlobOfAnEventCarryingTheHeaderContent() {
        handle(listener(vault), eventWithHeaderContent());

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(bodyBlobId)).isFalse();
    }

    private void handle(DeletedMessageVaultDeletionListener listener, MessageContentDeletionEvent event) {
        Mono.from(listener.reactiveEvent(event)).block();
    }

    private DeletedMessageVaultDeletionListener listener(DeletedMessageVault deletedMessageVault) {
        return listener(deletedMessageVault, MailboxBlobDeletionMode.ASYNCHRONOUS);
    }

    private DeletedMessageVaultDeletionListener listener(DeletedMessageVault deletedMessageVault, MailboxBlobDeletionMode blobDeletionMode) {
        SessionProvider sessionProvider = mock(SessionProvider.class);
        when(sessionProvider.createSystemSession(any())).thenReturn(mock(MailboxSession.class));
        return new DeletedMessageVaultDeletionListener(blobIdFactory, deletedMessageVault, blobStore, Clock.systemUTC(),
            messageIdManager, sessionProvider, blobDeletionMode);
    }

    private void lostAccess() {
        when(messageIdManager.accessibleMessagesReactive(any(), any())).thenReturn(Mono.just(ImmutableSet.of()));
    }

    private MessageContentDeletionEvent event(boolean messageDeleted) {
        return new MessageContentDeletionEvent(Event.EventId.random(), BOB, InMemoryId.of(18), MailboxACL.EMPTY, MESSAGE_ID,
            HEADER.length() + BODY.length(), Instant.parse("2026-12-15T08:00:00Z"), new Flags(), false,
            Optional.of(headerBlobId.asString()), Optional.empty(), bodyBlobId.asString(), Optional.empty(), messageDeleted);
    }

    private MessageContentDeletionEvent eventWithHeaderContent() {
        return new MessageContentDeletionEvent(Event.EventId.random(), BOB, InMemoryId.of(18), MailboxACL.EMPTY, MESSAGE_ID,
            HEADER.length() + BODY.length(), Instant.parse("2026-12-15T08:00:00Z"), new Flags(), false,
            Optional.empty(), Optional.of(HEADER), bodyBlobId.asString(), Optional.empty(), MESSAGE_DELETED);
    }

    private void deleteBlobs() {
        Mono.from(blobStore.delete(blobStore.getDefaultBucketName(), headerBlobId)).block();
        Mono.from(blobStore.delete(blobStore.getDefaultBucketName(), bodyBlobId)).block();
    }

    private boolean exists(BlobId blobId) {
        return Mono.from(blobStore.readBytes(blobStore.getDefaultBucketName(), blobId))
            .map(any -> true)
            .onErrorResume(ObjectNotFoundException.class, e -> Mono.just(false))
            .block();
    }

    private List<MessageId> vaultMessages() {
        return Flux.from(vault.search(BOB, ALL))
            .map(DeletedMessage::getMessageId)
            .collectList()
            .block();
    }
}
