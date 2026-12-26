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
            blobStore, blobStoreDAO, blobIdFactory, new BucketNameGenerator(clock), clock, VaultConfiguration.ENABLED_DEFAULT);
        messageIdManager = mock(MessageIdManager.class);
        lostAccess();

        headerBlobId = Mono.from(blobStore.save(blobStore.getDefaultBucketName(), HEADER.getBytes(StandardCharsets.UTF_8), BlobStore.StoragePolicy.LOW_COST)).block();
        bodyBlobId = Mono.from(blobStore.save(blobStore.getDefaultBucketName(), BODY.getBytes(StandardCharsets.UTF_8), BlobStore.StoragePolicy.LOW_COST)).block();
    }

    @Test
    void unreferencedMessageShouldCopyTheMessageThenDeleteItsBlobs() {
        handle(listener(vault), unreferencedEvent());

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(headerBlobId)).isFalse();
        assertThat(exists(bodyBlobId)).isFalse();
    }

    @Test
    void messageNotDeletedYetShouldKeepTheBlobs() {
        handle(listener(vault), contentDeletionEvent());

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(headerBlobId)).isTrue();
        assertThat(exists(bodyBlobId)).isTrue();
    }

    @Test
    void unreferencedMessageShouldBeCopiedBeforeDeletingItsBlobsWhenAConcurrentCopyReferencesIt() {
        when(messageIdManager.accessibleMessagesReactive(any(), any())).thenReturn(Mono.just(ImmutableSet.of(MESSAGE_ID)));

        handle(listener(vault), unreferencedEvent());

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(headerBlobId)).isFalse();
        assertThat(exists(bodyBlobId)).isFalse();
    }

    @Test
    void unreferencedMessageShouldKeepTheBodyBlobWhenTheHeaderBlobIsMissing() {
        Mono.from(blobStore.delete(blobStore.getDefaultBucketName(), headerBlobId)).block();

        handle(listener(vault), unreferencedEvent());

        assertThat(vaultMessages()).isEmpty();
        assertThat(exists(bodyBlobId)).isTrue();
    }

    @Test
    void unreferencedMessageShouldKeepTheHeaderBlobWhenTheBodyBlobIsMissing() {
        Mono.from(blobStore.delete(blobStore.getDefaultBucketName(), bodyBlobId)).block();

        handle(listener(vault), unreferencedEvent());

        assertThat(vaultMessages()).isEmpty();
        assertThat(exists(headerBlobId)).isTrue();
    }

    @Test
    void unreferencedMessageShouldSucceedWhenTheBlobsAreAlreadyDeleted() {
        deleteBlobs();

        handle(listener(vault), unreferencedEvent());

        assertThat(vaultMessages()).isEmpty();
    }

    @Test
    void messageNotDeletedYetShouldSucceedWhenTheBlobsAreAlreadyDeleted() {
        deleteBlobs();

        handle(listener(vault), contentDeletionEvent());

        assertThat(vaultMessages()).isEmpty();
    }

    @Test
    void bothEventsOfADeletedMessageShouldCopyItOnce() {
        DeletedMessageVault spiedVault = spy(vault);
        DeletedMessageVaultDeletionListener listener = listener(spiedVault);

        handle(listener, contentDeletionEvent());
        handle(listener, unreferencedEvent());

        verify(spiedVault, times(1)).append(any(), any());
        assertThat(exists(headerBlobId)).isFalse();
        assertThat(exists(bodyBlobId)).isFalse();
    }

    @Test
    void firstEventHandledAfterTheDeletedEventShouldNotCopyAgain() {
        DeletedMessageVault spiedVault = spy(vault);
        DeletedMessageVaultDeletionListener listener = listener(spiedVault);

        handle(listener, unreferencedEvent());
        handle(listener, contentDeletionEvent());

        verify(spiedVault, times(1)).append(any(), any());
        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
    }

    @Test
    void unreferencedMessageShouldKeepTheBlobsWhenTheCopyFails() {
        DeletedMessageVault failingVault = mock(DeletedMessageVault.class);
        when(failingVault.contains(any(), any())).thenReturn(Mono.just(false));
        when(failingVault.append(any(), any())).thenReturn(Mono.error(new RuntimeException("vault failure")));

        assertThatThrownBy(() -> handle(listener(failingVault), unreferencedEvent()))
            .hasMessage("vault failure");

        assertThat(exists(headerBlobId)).isTrue();
        assertThat(exists(bodyBlobId)).isTrue();
    }

    @Test
    void unreferencedMessageShouldBeIdempotent() {
        DeletedMessageVaultDeletionListener listener = listener(vault);

        handle(listener, unreferencedEvent());
        handle(listener, unreferencedEvent());

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(bodyBlobId)).isFalse();
    }

    @Test
    void unreferencedMessageShouldDeleteTheBodyBlobOfAnEventCarryingTheHeaderContent() {
        handle(listener(vault), eventWithHeaderContent());

        assertThat(vaultMessages()).containsExactly(MESSAGE_ID);
        assertThat(exists(bodyBlobId)).isFalse();
    }

    private void handle(DeletedMessageVaultDeletionListener listener, Event event) {
        Mono.from(listener.reactiveEvent(event)).block();
    }

    private DeletedMessageVaultDeletionListener listener(DeletedMessageVault deletedMessageVault) {
        SessionProvider sessionProvider = mock(SessionProvider.class);
        when(sessionProvider.createSystemSession(any())).thenReturn(mock(MailboxSession.class));
        return new DeletedMessageVaultDeletionListener(blobIdFactory, deletedMessageVault, blobStore, Clock.systemUTC(),
            messageIdManager, sessionProvider);
    }

    private void lostAccess() {
        when(messageIdManager.accessibleMessagesReactive(any(), any())).thenReturn(Mono.just(ImmutableSet.of()));
    }

    private MessageContentDeletionEvent contentDeletionEvent() {
        return contentDeletionEvent(Optional.of(headerBlobId.asString()), Optional.empty(), true);
    }

    private MessageContentDeletionEvent unreferencedEvent() {
        return contentDeletionEvent(Optional.of(headerBlobId.asString()), Optional.empty(), false);
    }

    private MessageContentDeletionEvent eventWithHeaderContent() {
        return contentDeletionEvent(Optional.empty(), Optional.of(HEADER), false);
    }

    private MessageContentDeletionEvent contentDeletionEvent(Optional<String> headerBlobId, Optional<String> headerContent, boolean hasAdditionalReferences) {
        return new MessageContentDeletionEvent(Event.EventId.random(), BOB, InMemoryId.of(18), MailboxACL.EMPTY, MESSAGE_ID,
            HEADER.length() + BODY.length(), Instant.parse("2026-12-15T08:00:00Z"), new Flags(), false,
            headerBlobId, headerContent, bodyBlobId.asString(), Optional.empty(), hasAdditionalReferences);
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
