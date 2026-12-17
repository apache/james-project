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

import static org.apache.james.backends.cassandra.init.configuration.JamesExecutionProfiles.ConsistencyChoice.STRONG;
import static org.apache.james.backends.cassandra.init.configuration.JamesExecutionProfiles.ConsistencyChoice.WEAK;
import static org.apache.james.util.FunctionalUtils.negate;

import java.time.Duration;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.mail.Flags;

import org.apache.james.backends.cassandra.init.configuration.CassandraConfiguration;
import org.apache.james.backends.cassandra.init.configuration.JamesExecutionProfiles;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.events.EventBus;
import org.apache.james.events.EventListener;
import org.apache.james.events.Group;
import org.apache.james.mailbox.acl.ACLDiff;
import org.apache.james.mailbox.cassandra.ids.CassandraId;
import org.apache.james.mailbox.cassandra.ids.CassandraMessageId;
import org.apache.james.mailbox.cassandra.mail.ACLMapper;
import org.apache.james.mailbox.cassandra.mail.CassandraApplicableFlagDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraAttachmentDAOV2;
import org.apache.james.mailbox.cassandra.mail.CassandraDeletedMessageDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraFirstUnseenDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraMailboxCounterDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraMailboxRecentsDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraMessageDAOV3;
import org.apache.james.mailbox.cassandra.mail.CassandraMessageIdDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraMessageIdToImapUidDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraThreadDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraThreadLookupDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraUserMailboxRightsDAO;
import org.apache.james.mailbox.cassandra.mail.MessageRepresentation;
import org.apache.james.mailbox.events.MailboxEvents.Expunged;
import org.apache.james.mailbox.events.MailboxEvents.MailboxDeletion;
import org.apache.james.mailbox.events.MailboxEvents.MessageContentDeletionEvent;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.ThreadId;
import org.apache.james.mailbox.store.MailboxBlobDeletionMode;
import org.apache.james.mailbox.store.event.EventFactory;
import org.apache.james.mailbox.store.mail.MessageMapper;
import org.apache.james.util.AuditTrail;
import org.apache.james.util.streams.Limit;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * This listener cleans Cassandra metadata up. It retrieves dandling unreferenced metadata after the delete operation
 * had been conducted out. Then it deletes the lower levels first so that upon failures undeleted metadata can still be
 * reached.
 *
 * This cleanup is not needed for strict correctness from a MailboxManager point of view thus it could be carried out
 * asynchronously, via mailbox listeners so that it can be retried.
 *
 * Mailbox listener failures lead to eventBus retrying their execution, it ensures the result of the deletion to be
 * idempotent.
 */
public class DeleteMessageListener implements EventListener.ReactiveGroupEventListener {
    public static final String CONTENT_DELETION = "contentDeletion";

    private static final Logger LOGGER = LoggerFactory.getLogger(DeleteMessageListener.class);
    private static final Optional<CassandraId> ALL_MAILBOXES = Optional.empty();
    private static final Retry UNREFERENCED_EVENT_DISPATCH_RETRY = Retry.backoff(3, Duration.ofMillis(100)).maxBackoff(Duration.ofSeconds(1));

    public static class DeleteMessageListenerGroup extends Group {

    }

    private final CassandraThreadDAO threadDAO;
    private final CassandraThreadLookupDAO threadLookupDAO;
    private final CassandraMessageIdToImapUidDAO imapUidDAO;
    private final CassandraMessageIdDAO messageIdDAO;
    private final CassandraMessageDAOV3 messageDAOV3;
    private final CassandraAttachmentDAOV2 attachmentDAO;
    private final ACLMapper aclMapper;
    private final CassandraUserMailboxRightsDAO rightsDAO;
    private final CassandraApplicableFlagDAO applicableFlagDAO;
    private final CassandraFirstUnseenDAO firstUnseenDAO;
    private final CassandraDeletedMessageDAO deletedMessageDAO;
    private final CassandraMailboxCounterDAO counterDAO;
    private final CassandraMailboxRecentsDAO recentsDAO;
    private final BlobStore blobStore;
    private final CassandraConfiguration cassandraConfiguration;
    private final EventBus contentDeletionEventBus;
    private final MailboxBlobDeletionMode blobDeletionMode;

    @Inject
    public DeleteMessageListener(CassandraThreadDAO threadDAO, CassandraThreadLookupDAO threadLookupDAO,
                                 CassandraMessageIdToImapUidDAO imapUidDAO, CassandraMessageIdDAO messageIdDAO,
                                 CassandraMessageDAOV3 messageDAOV3, CassandraAttachmentDAOV2 attachmentDAO,
                                 ACLMapper aclMapper,
                                 CassandraUserMailboxRightsDAO rightsDAO, CassandraApplicableFlagDAO applicableFlagDAO,
                                 CassandraFirstUnseenDAO firstUnseenDAO, CassandraDeletedMessageDAO deletedMessageDAO,
                                 CassandraMailboxCounterDAO counterDAO, CassandraMailboxRecentsDAO recentsDAO, BlobStore blobStore,
                                 CassandraConfiguration cassandraConfiguration,
                                 @Named(CONTENT_DELETION) EventBus contentDeletionEventBus,
                                 MailboxBlobDeletionMode blobDeletionMode) {
        this.threadDAO = threadDAO;
        this.threadLookupDAO = threadLookupDAO;
        this.imapUidDAO = imapUidDAO;
        this.messageIdDAO = messageIdDAO;
        this.messageDAOV3 = messageDAOV3;
        this.attachmentDAO = attachmentDAO;
        this.aclMapper = aclMapper;
        this.rightsDAO = rightsDAO;
        this.applicableFlagDAO = applicableFlagDAO;
        this.firstUnseenDAO = firstUnseenDAO;
        this.deletedMessageDAO = deletedMessageDAO;
        this.counterDAO = counterDAO;
        this.recentsDAO = recentsDAO;
        this.blobStore = blobStore;
        this.cassandraConfiguration = cassandraConfiguration;
        this.contentDeletionEventBus = contentDeletionEventBus;
        this.blobDeletionMode = blobDeletionMode;
    }

    @Override
    public Group getDefaultGroup() {
        return new DeleteMessageListenerGroup();
    }

    @Override
    public boolean isHandling(Event event) {
        return event instanceof Expunged || event instanceof MailboxDeletion;
    }

    @Override
    public Publisher<Void> reactiveEvent(Event event) {
        if (event instanceof Expunged) {
            Expunged expunged = (Expunged) event;

            return handleMessageDeletion(expunged);
        }
        if (event instanceof MailboxDeletion) {
            MailboxDeletion mailboxDeletion = (MailboxDeletion) event;

            CassandraId mailboxId = (CassandraId) mailboxDeletion.getMailboxId();

            return handleMailboxDeletion(mailboxId, mailboxDeletion.getMailboxPath(), mailboxDeletion.getMailboxACL());
        }
        return Mono.empty();
    }

    private Mono<Void> handleMailboxDeletion(CassandraId mailboxId, MailboxPath path, MailboxACL mailboxACL) {
        int prefetch = 1;
        return Flux.mergeDelayError(prefetch,
                messageIdDAO.retrieveMessages(mailboxId, MessageRange.all(), Limit.unlimited())
                    .concatMap(metadata -> handleMessageDeletionAsPartOfMailboxDeletion((CassandraMessageId) metadata.getComposedMessageId().getComposedMessageId().getMessageId(),
                            metadata.getComposedMessageId().getThreadId(), metadata.getComposedMessageId().getFlags(), mailboxId, path.getUser(), path, mailboxACL)
                        .then(messageIdDAO.delete(mailboxId, metadata.getComposedMessageId().getComposedMessageId().getUid()))),
                deleteAcl(mailboxId),
                applicableFlagDAO.delete(mailboxId),
                firstUnseenDAO.removeAll(mailboxId),
                deletedMessageDAO.removeAll(mailboxId),
                counterDAO.delete(mailboxId),
                recentsDAO.delete(mailboxId))
            .then();
    }

    private Mono<Void> handleMessageDeletion(Expunged expunged) {
        return Flux.fromIterable(expunged.getExpunged().values())
            .concatMap(metaData -> handleMessageDeletion((CassandraMessageId) metaData.getMessageId(),
                expunged.getMailboxId(), metaData.getThreadId(), metaData.getFlags(), expunged.getMailboxPath().getUser(), expunged.getMailboxPath()))
            .then();
    }

    private Mono<MailboxACL> getMailboxACL(CassandraId mailboxId) {
        return aclMapper.getACL(mailboxId)
            .defaultIfEmpty(MailboxACL.EMPTY);
    }

    private Mono<Void> deleteAcl(CassandraId mailboxId) {
        return aclMapper.getACL(mailboxId)
            .flatMap(acl -> rightsDAO.update(mailboxId, ACLDiff.computeDiff(acl, MailboxACL.EMPTY))
                .then(aclMapper.delete(mailboxId)));
    }

    private Mono<Void> handleMessageDeletion(CassandraMessageId messageId, MailboxId mailboxId, ThreadId threadId, Flags flags, Username owner, MailboxPath mailboxPath) {
        return Mono.zip(readMessage(messageId), getMailboxACL((CassandraId) mailboxId))
            .flatMap(tuple -> dispatchThenKeepIfUnreferenced(Mono.defer(() -> isUnreferenced(messageId)),
                    dispatchMessageContentDeletionEvent(mailboxId, owner, tuple.getT2(), flags, tuple.getT1(), mailboxPath), tuple.getT1())
                .flatMap(message -> deleteMessage(message, messageId, threadId,
                    dispatchMessageUnreferencedEvent(mailboxId, owner, tuple.getT2(), flags, message, mailboxPath))));
    }

    private Mono<Void> deleteMessage(MessageRepresentation message, CassandraMessageId messageId, ThreadId threadId, Mono<Void> dispatchMessageUnreferencedEvent) {
        return deleteUnreferencedAttachments(message)
            .then(deleteMessageBlobs(message))
            .then(messageDAOV3.delete(messageId))
            .then(dispatchMessageUnreferencedEvent)
            .then(threadLookupDAO.selectOneRow(threadId, messageId)
                .flatMap(key -> threadDAO.deleteSome(key.getUsername(), key.getMimeMessageIds())
                    .collectList()))
            .then(threadLookupDAO.deleteOneRow(threadId, messageId));
    }

    /**
     * Checks the references before dispatching: the event must be emitted after the check that leads to deleting the message.
     *
     * Listeners of the content deletion event, like the deleted message vault, look at whether the owner still accesses the message
     * when they handle it. Checking the references after the dispatch let another deletion of the same message happen in between:
     * that deletion could not read the message deleted here and emitted nothing, while the event emitted here was handled before
     * that deletion, when the message was still referenced. No listener then saw the message as lost.
     *
     * The references are checked again after the dispatch, right before deleting: a copy made while the event was dispatched
     * keeps the message.
     */
    private Mono<MessageRepresentation> dispatchThenKeepIfUnreferenced(Mono<Boolean> isUnreferenced, Mono<Void> dispatch, MessageRepresentation message) {
        return isUnreferenced
            .flatMap(unreferenced -> dispatch.thenReturn(unreferenced))
            .filter(Boolean::booleanValue)
            .filterWhen(any -> isUnreferenced)
            .map(any -> message);
    }

    private Mono<Void> dispatchMessageContentDeletionEvent(MailboxId mailboxId, Username owner, MailboxACL mailboxACL, Flags flags, MessageRepresentation message, MailboxPath mailboxPath) {
        AuditTrail.entry()
            .action("DELETION")
            .username(owner::asString)
            .parameters(() -> ImmutableMap.of(
                "mailboxId", mailboxId.serialize(),
                "messageId", message.getMessageId().serialize(),
                "size", Long.toString(message.getSize())))
            .log("Message deleted");

        return Mono.from(contentDeletionEventBus.dispatch(messageContentDeletionEvent(mailboxId, owner, mailboxACL, flags, message, mailboxPath, true),
            ImmutableSet.of()));
    }

    /**
     * Sent after the message metadata is deleted, so no mailbox can reference the message again. Only in ASYNCHRONOUS mode,
     * where the header and body blobs are still stored.
     *
     * A retry of the mailbox event cannot send it again, as the message can not be read any more: the send is retried here.
     * When it still fails, the blobs are left, never a message without content, and their ids are logged for a manual cleanup.
     */
    private Mono<Void> dispatchMessageUnreferencedEvent(MailboxId mailboxId, Username owner, MailboxACL mailboxACL, Flags flags, MessageRepresentation message, MailboxPath mailboxPath) {
        if (blobDeletionMode != MailboxBlobDeletionMode.ASYNCHRONOUS) {
            return Mono.empty();
        }
        return Mono.defer(() -> {
            MessageContentDeletionEvent event = messageContentDeletionEvent(mailboxId, owner, mailboxACL, flags, message, mailboxPath, false);
            return Mono.defer(() -> Mono.from(contentDeletionEventBus.dispatch(event, ImmutableSet.of())))
                .retryWhen(UNREFERENCED_EVENT_DISPATCH_RETRY)
                .onErrorResume(e -> {
                    LOGGER.error("Could not send the content deletion event of unreferenced message {} of {}: its header blob {} and body blob {} are left in the blob store",
                        message.getMessageId().serialize(), owner.asString(), message.getHeaderId().asString(), message.getBodyId().asString(), e);
                    return Mono.empty();
                });
        });
    }

    private MessageContentDeletionEvent messageContentDeletionEvent(MailboxId mailboxId, Username owner, MailboxACL mailboxACL, Flags flags, MessageRepresentation message, MailboxPath mailboxPath, boolean hasAdditionalReferences) {
        return EventFactory.messageContentDeleted()
            .randomEventId()
            .user(owner)
            .mailboxId(mailboxId)
            .mailboxACL(mailboxACL)
            .messageId(message.getMessageId())
            .size(message.getSize())
            .instant(message.getInternalDate().toInstant())
            .flags(flags)
            .hasAttachments(!message.getAttachments().isEmpty())
            .bodyBlobId(message.getBodyId().asString())
            .headerBlobId(message.getHeaderId().asString())
            .mailboxPath(mailboxPath.asString())
            .hasAdditionalReferences(hasAdditionalReferences)
            .build();
    }

    /**
     * Reads the message before unreferencing it from the deleted mailbox: once unreferenced, the expunge of another copy can delete it,
     * and it could not be read any more to emit its content deletion event.
     *
     * Unreferences it before checking the references: an expunge of another copy handled meanwhile then sees it unreferenced.
     * The messageIdDAO row, deleted last, keeps it listed for retries.
     */
    private Mono<Void> handleMessageDeletionAsPartOfMailboxDeletion(CassandraMessageId messageId, ThreadId threadId, Flags flags, CassandraId excludedId, Username owner, MailboxPath mailboxPath, MailboxACL mailboxACL) {
        Mono<Void> unreference = imapUidDAO.delete(messageId, excludedId);

        return readMessage(messageId)
            .flatMap(message -> unreference.thenReturn(message))
            .switchIfEmpty(unreference.then(Mono.<MessageRepresentation>empty()))
            .flatMap(message -> dispatchThenKeepIfUnreferenced(Mono.defer(() -> isUnreferenced(messageId, excludedId)),
                dispatchMessageContentDeletionEvent(excludedId, owner, mailboxACL, flags, message, mailboxPath), message))
            .flatMap(message -> deleteMessage(message, messageId, threadId,
                dispatchMessageUnreferencedEvent(excludedId, owner, mailboxACL, flags, message, mailboxPath)));
    }

    private Mono<Void> deleteMessageBlobs(MessageRepresentation message) {
        if (blobDeletionMode == MailboxBlobDeletionMode.ASYNCHRONOUS) {
            return Mono.empty();
        }
        return Flux.merge(
                blobStore.delete(blobStore.getDefaultBucketName(), message.getHeaderId()),
                blobStore.delete(blobStore.getDefaultBucketName(), message.getBodyId()))
            .then();
    }

    private Mono<MessageRepresentation> readMessage(CassandraMessageId id) {
        return messageDAOV3.retrieveMessage(id, MessageMapper.FetchType.METADATA);
    }

    private Mono<Void> deleteUnreferencedAttachments(MessageRepresentation message) {
        return Flux.fromIterable(message.getAttachments())
            .concatMap(attachment -> attachmentDAO.getAttachment(attachment.getAttachmentId())
                .map(CassandraAttachmentDAOV2.DAOAttachment::getBlobId)
                .flatMap(blobId -> Mono.from(blobStore.delete(blobStore.getDefaultBucketName(), blobId)))
                .then(attachmentDAO.delete(attachment.getAttachmentId())))
            .then();
    }

    private Mono<Boolean> isUnreferenced(CassandraMessageId id) {
        return imapUidDAO.retrieve(id, ALL_MAILBOXES, chooseReadConsistencyUponWrites())
            .hasElements()
            .map(negate());
    }

    private Mono<Boolean> isUnreferenced(CassandraMessageId id, CassandraId excludedId) {
        return imapUidDAO.retrieve(id, ALL_MAILBOXES, chooseReadConsistencyUponWrites())
            .filter(metadata -> !metadata.getComposedMessageId().getComposedMessageId().getMailboxId().equals(excludedId))
            .hasElements()
            .map(negate());
    }

    private JamesExecutionProfiles.ConsistencyChoice chooseReadConsistencyUponWrites() {
        if (cassandraConfiguration.isMessageWriteStrongConsistency()) {
            return STRONG;
        }
        return WEAK;
    }
}
