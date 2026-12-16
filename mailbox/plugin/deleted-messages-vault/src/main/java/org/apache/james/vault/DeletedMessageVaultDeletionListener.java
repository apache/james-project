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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Optional;
import java.util.Set;

import jakarta.inject.Inject;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.ObjectNotFoundException;
import org.apache.james.core.MailAddress;
import org.apache.james.core.MaybeSender;
import org.apache.james.events.Event;
import org.apache.james.events.EventListener;
import org.apache.james.events.Group;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageIdManager;
import org.apache.james.mailbox.SessionProvider;
import org.apache.james.mailbox.events.MailboxEvents.MessageContentDeletionEvent;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.store.MailboxBlobDeletionMode;
import org.apache.james.mime4j.MimeIOException;
import org.apache.james.mime4j.codec.DecodeMonitor;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.dom.address.Mailbox;
import org.apache.james.mime4j.message.DefaultMessageBuilder;
import org.apache.james.mime4j.stream.MimeConfig;
import org.apache.james.server.core.Envelope;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableSet;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class DeletedMessageVaultDeletionListener implements EventListener.ReactiveGroupEventListener {
    public static class DeletedMessageVaultListenerGroup extends Group {

    }

    private static final Group DELETED_MESSAGE_VAULT_DELETION_GROUP = new DeletedMessageVaultListenerGroup();
    private static final Logger LOGGER = LoggerFactory.getLogger(DeletedMessageVaultDeletionListener.class);

    private final BlobId.Factory blobIdFactory;
    private final DeletedMessageVault deletedMessageVault;
    private final BlobStore blobStore;
    private final Clock clock;
    private final MessageIdManager messageIdManager;
    private final SessionProvider sessionProvider;
    private final MailboxBlobDeletionMode blobDeletionMode;

    @Inject
    public DeletedMessageVaultDeletionListener(BlobId.Factory blobIdFactory, DeletedMessageVault deletedMessageVault,
                                               BlobStore blobStore, Clock clock, MessageIdManager messageIdManager,
                                               SessionProvider sessionProvider, MailboxBlobDeletionMode blobDeletionMode) {
        this.blobIdFactory = blobIdFactory;
        this.deletedMessageVault = deletedMessageVault;
        this.blobStore = blobStore;
        this.clock = clock;
        this.messageIdManager = messageIdManager;
        this.sessionProvider = sessionProvider;
        this.blobDeletionMode = blobDeletionMode;
    }

    @Override
    public Group getDefaultGroup() {
        return DELETED_MESSAGE_VAULT_DELETION_GROUP;
    }

    @Override
    public boolean isHandling(Event event) {
        return event instanceof MessageContentDeletionEvent;
    }

    /**
     * With {@link MailboxBlobDeletionMode#ASYNCHRONOUS}, the mailbox sends a second event, flagged {@code messageDeleted}, once
     * it deleted the message: this listener then deletes its header and body blobs. Subclasses overriding this method must
     * keep that deletion.
     */
    @Override
    public Publisher<Void> reactiveEvent(Event event) {
        if (event instanceof MessageContentDeletionEvent contentDeletionEvent) {
            if (!blobDeletionMode.defersBlobDeletion()) {
                return forMessage(contentDeletionEvent);
            }
            Mono<Void> copy = forMessage(contentDeletionEvent)
                .onErrorResume(ObjectNotFoundException.class, e -> {
                    LOGGER.info("Blobs of message {} are already deleted, the event sent once it was deleted copied it to the deleted message vault", contentDeletionEvent.messageId());
                    return Mono.empty();
                });
            if (contentDeletionEvent.messageDeleted()) {
                return copy.then(deleteDeferredBlobs(contentDeletionEvent));
            }
            return copy;
        }

        return Mono.empty();
    }

    private Mono<Void> deleteDeferredBlobs(MessageContentDeletionEvent contentDeletionEvent) {
        return Flux.concat(
                Mono.justOrEmpty(contentDeletionEvent.headerBlobId())
                    .flatMap(headerBlobId -> Mono.from(blobStore.delete(blobStore.getDefaultBucketName(), blobIdFactory.parse(headerBlobId)))),
                Mono.from(blobStore.delete(blobStore.getDefaultBucketName(), blobIdFactory.parse(contentDeletionEvent.bodyBlobId()))))
            .then();
    }

    public Mono<Void> forMessage(MessageContentDeletionEvent messageContentDeletionEvent) {
        return hasLostAccess(messageContentDeletionEvent)
            .filter(Boolean::booleanValue)
            .filterWhen(any -> isNotInTheVaultYet(messageContentDeletionEvent))
            .flatMap(any -> fetchMessageHeaderBytes(messageContentDeletionEvent))
            .flatMap(bytes -> {
                Optional<Message> mimeMessage = parseMessage(new ByteArrayInputStream(bytes), messageContentDeletionEvent.messageId());
                DeletedMessage deletedMessage = DeletedMessage.builder()
                    .messageId(messageContentDeletionEvent.messageId())
                    .originMailboxes(messageContentDeletionEvent.mailboxId())
                    .user(messageContentDeletionEvent.getUsername())
                    .deliveryDate(ZonedDateTime.ofInstant(messageContentDeletionEvent.internalDate(), ZoneOffset.UTC))
                    .deletionDate(ZonedDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                    .sender(retrieveSender(mimeMessage))
                    .recipients(retrieveRecipients(mimeMessage))
                    .hasAttachment(messageContentDeletionEvent.hasAttachments())
                    .size(messageContentDeletionEvent.size())
                    .subject(mimeMessage.map(Message::getSubject))
                    .build();

                return Mono.from(blobStore.readReactive(blobStore.getDefaultBucketName(), blobIdFactory.parse(messageContentDeletionEvent.bodyBlobId()), BlobStore.StoragePolicy.LOW_COST))
                    .map(bodyStream -> new SequenceInputStream(new ByteArrayInputStream(bytes), bodyStream))
                    .flatMap(bodyStream -> Mono.from(deletedMessageVault.append(deletedMessage, bodyStream)));
            })
            .then();
    }

    /**
     * With {@link MailboxBlobDeletionMode#ASYNCHRONOUS}, both events of a deleted message ask for its copy.
     */
    private Mono<Boolean> isNotInTheVaultYet(MessageContentDeletionEvent messageContentDeletionEvent) {
        if (!blobDeletionMode.defersBlobDeletion()) {
            return Mono.just(true);
        }
        return Mono.from(deletedMessageVault.contains(messageContentDeletionEvent.getUsername(), messageContentDeletionEvent.messageId()))
            .map(contained -> !contained);
    }

    private Mono<Boolean> hasLostAccess(MessageContentDeletionEvent messageContentDeletionEvent) {
        MailboxSession session = sessionProvider.createSystemSession(messageContentDeletionEvent.getUsername());

        return Mono.from(messageIdManager.accessibleMessagesReactive(ImmutableSet.of(messageContentDeletionEvent.messageId()), session))
            .map(accessibleMessages -> !accessibleMessages.contains(messageContentDeletionEvent.messageId()));
    }

    private Mono<byte[]> fetchMessageHeaderBytes(MessageContentDeletionEvent messageContentDeletionEvent) {
        return Mono.justOrEmpty(messageContentDeletionEvent.headerBlobId())
            .flatMap(headerBlobId -> Mono.from(blobStore.readBytes(blobStore.getDefaultBucketName(), blobIdFactory.parse(headerBlobId), BlobStore.StoragePolicy.LOW_COST)))
            .switchIfEmpty(Mono.justOrEmpty(messageContentDeletionEvent.headerContent())
                .map(headerContent -> headerContent.getBytes(StandardCharsets.UTF_8))
                .switchIfEmpty(Mono.error(() -> new IllegalArgumentException("No header content nor header blob id provided"))));
    }

    private Optional<Message> parseMessage(InputStream inputStream, MessageId messageId) {
        DefaultMessageBuilder messageBuilder = new DefaultMessageBuilder();
        messageBuilder.setMimeEntityConfig(MimeConfig.PERMISSIVE);
        messageBuilder.setDecodeMonitor(DecodeMonitor.SILENT);
        try {
            return Optional.ofNullable(messageBuilder.parseMessage(inputStream));
        } catch (MimeIOException e) {
            LOGGER.warn("Can not parse the message {}", messageId, e);
            return Optional.empty();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private MaybeSender retrieveSender(Optional<Message> mimeMessage) {
        return mimeMessage
            .map(Message::getSender)
            .map(Mailbox::getAddress)
            .map(MaybeSender::getMailSender)
            .orElse(MaybeSender.nullSender());
    }

    private Set<MailAddress> retrieveRecipients(Optional<Message> maybeMessage) {
        return maybeMessage.map(message -> Envelope.fromMime4JMessage(message, Envelope.ValidationPolicy.IGNORE))
            .map(Envelope::getRecipients)
            .orElse(ImmutableSet.of());
    }
}
