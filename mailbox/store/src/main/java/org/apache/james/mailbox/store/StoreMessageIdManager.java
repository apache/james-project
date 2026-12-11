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

package org.apache.james.mailbox.store;

import static org.apache.james.mailbox.events.MailboxEvents.Added.IS_APPENDED;
import static org.apache.james.mailbox.events.MailboxEvents.Added.IS_DELIVERY;
import static org.apache.james.util.ReactorUtils.DEFAULT_CONCURRENCY;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

import jakarta.inject.Inject;
import jakarta.mail.Flags;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.events.EventBus;
import org.apache.james.events.EventBus.EventWithRegistrationKey;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageIdManager;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MetadataWithMailboxId;
import org.apache.james.mailbox.RightManager;
import org.apache.james.mailbox.events.MailboxIdRegistrationKey;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.OverQuotaException;
import org.apache.james.mailbox.exception.TooManyUserFlagsException;
import org.apache.james.mailbox.extension.PreDeletionHook;
import org.apache.james.mailbox.model.ComposedMessageIdWithMetaData;
import org.apache.james.mailbox.model.DeleteResult;
import org.apache.james.mailbox.model.FetchGroup;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MessageMetaData;
import org.apache.james.mailbox.model.MessageMoves;
import org.apache.james.mailbox.model.MessageResult;
import org.apache.james.mailbox.model.QuotaRoot;
import org.apache.james.mailbox.model.UpdatedFlags;
import org.apache.james.mailbox.quota.QuotaManager;
import org.apache.james.mailbox.quota.QuotaRootResolver;
import org.apache.james.mailbox.store.event.EventFactory;
import org.apache.james.mailbox.store.mail.FetchGroupConverter;
import org.apache.james.mailbox.store.mail.MailboxMapper;
import org.apache.james.mailbox.store.mail.MessageIdMapper;
import org.apache.james.mailbox.store.mail.MessageMapper;
import org.apache.james.mailbox.store.mail.model.MailboxMessage;
import org.apache.james.mailbox.store.mail.model.Message;
import org.apache.james.mailbox.store.quota.QuotaChecker;
import org.apache.james.util.FunctionalUtils;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.github.fge.lambdas.functions.ThrowingFunction;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuple2;

public class StoreMessageIdManager implements MessageIdManager {

    public static final int SET_FLAGS_CONCURRENCY = 4;

    public static ImmutableSet<MailboxId> toMailboxIds(List<MailboxMessage> mailboxMessages) {
        return mailboxMessages
            .stream()
            .map(MailboxMessage::getMailboxId)
            .collect(ImmutableSet.toImmutableSet());
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(StoreMessageIdManager.class);

    private final RightManager rightManager;
    private final MailboxSessionMapperFactory mailboxSessionMapperFactory;
    private final EventBus eventBus;
    private final QuotaManager quotaManager;
    private final QuotaRootResolver quotaRootResolver;
    private final PreDeletionHooks preDeletionHooks;

    @Inject
    public StoreMessageIdManager(RightManager rightManager, MailboxSessionMapperFactory mailboxSessionMapperFactory,
                                 EventBus eventBus, QuotaManager quotaManager, QuotaRootResolver quotaRootResolver,
                                 PreDeletionHooks preDeletionHooks) {
        this.rightManager = rightManager;
        this.mailboxSessionMapperFactory = mailboxSessionMapperFactory;
        this.eventBus = eventBus;
        this.quotaManager = quotaManager;
        this.quotaRootResolver = quotaRootResolver;
        this.preDeletionHooks = preDeletionHooks;
    }

    @Override
    public void setFlags(Flags newState, MessageManager.FlagsUpdateMode replace, MessageId messageId, List<MailboxId> mailboxIds, MailboxSession mailboxSession) throws MailboxException {
        MailboxReactorUtils.block(setFlagsReactive(newState, replace, messageId, mailboxIds, mailboxSession));
    }

    @Override
    public Mono<Void> setFlagsReactive(Flags newState, MessageManager.FlagsUpdateMode replace, MessageId messageId, List<MailboxId> mailboxIds, MailboxSession mailboxSession) {
        return setFlagsReactiveWithoutEventPublishing(newState, replace, messageId, mailboxIds, mailboxSession)
            .collectList()
            .flatMap(eventBus::dispatch);
    }

    private Flux<EventWithRegistrationKey> setFlagsReactiveWithoutEventPublishing(Flags newState, MessageManager.FlagsUpdateMode replace, MessageId messageId, List<MailboxId> mailboxIds, MailboxSession mailboxSession) {
        return Flux.fromIterable(mailboxIds)
            .flatMap(mailboxSessionMapperFactory.getMailboxMapper(mailboxSession)::findMailboxById, SET_FLAGS_CONCURRENCY)
            .collect(ImmutableList.toImmutableList())
            .zipWith(storedFlags(messageId, replace, mailboxSession))
            .flatMapMany(Throwing.<Tuple2<ImmutableList<Mailbox>, Map<MailboxId, Flags>>, Flux<EventWithRegistrationKey>>function(mailboxesAndStoredFlags -> {
                List<Mailbox> targetMailboxes = mailboxesAndStoredFlags.getT1();
                assertFlagsRightsOnMailboxes(targetMailboxes, newState, replace, mailboxesAndStoredFlags.getT2(), mailboxSession);

                return mailboxSessionMapperFactory.getMessageIdMapper(mailboxSession)
                    .setFlags(messageId, mailboxIds, newState, replace)
                    .flatMapIterable(updatedFlags -> updatedFlags.asMap().entrySet())
                    .concatMap(entry -> flagsChangedEvent(mailboxSession, entry.getKey(), ImmutableList.copyOf(entry.getValue()), targetMailboxes));
            }).sneakyThrow());
    }

    private Mono<Map<MailboxId, Flags>> storedFlags(MessageId messageId, MessageManager.FlagsUpdateMode updateMode, MailboxSession mailboxSession) {
        if (updateMode != MessageManager.FlagsUpdateMode.REPLACE) {
            return Mono.just(ImmutableMap.of());
        }
        return Flux.from(mailboxSessionMapperFactory.getMessageIdMapper(mailboxSession).findMetadata(messageId))
            .collectMap(metaData -> metaData.getComposedMessageId().getMailboxId(), ComposedMessageIdWithMetaData::getFlags);
    }

    private void assertFlagsRightsOnMailboxes(Collection<Mailbox> mailboxes, Flags newState, MessageManager.FlagsUpdateMode updateMode,
                                              Map<MailboxId, Flags> storedFlags, MailboxSession mailboxSession) throws MailboxNotFoundException {
        Optional<Mailbox> firstForbiddenMailbox = mailboxes.stream()
            .filter(mailbox -> !canWriteFlags(rightManager.myRights(mailbox, mailboxSession),
                flagsToWrite(newState, updateMode, Optional.ofNullable(storedFlags.get(mailbox.getMailboxId())))))
            .findFirst();

        if (firstForbiddenMailbox.isPresent()) {
            MailboxId mailboxId = firstForbiddenMailbox.get().getMailboxId();
            LOGGER.info("Missing rights to update flags {} in mailbox with Id {} for {}", newState, mailboxId, mailboxSession.getUser().asString());
            throw new MailboxNotFoundException(firstForbiddenMailbox.get().generateAssociatedPath());
        }
    }

    private static Flags flagsToWrite(Flags newState, MessageManager.FlagsUpdateMode updateMode, Optional<Flags> storedFlags) {
        if (updateMode == MessageManager.FlagsUpdateMode.REPLACE) {
            // Only the flags actually changed by the replacement need to be checked, as JMAP replaces the whole set of flags
            return storedFlags
                .map(stored -> UpdatedFlags.modifiedFlags(stored, newState))
                .orElseGet(Flags::new);
        }
        return newState;
    }

    /**
     * Mirrors StoreMessageManager::ensureFlagsWrite: 's' is needed for \Seen, 't' for \Deleted and 'w' for any other flag.
     */
    private static boolean canWriteFlags(MailboxACL.Rfc4314Rights myRights, Flags flags) {
        boolean canWriteSomeFlag = myRights.contains(Right.Write)
            || myRights.contains(Right.WriteSeenFlag)
            || myRights.contains(Right.DeleteMessages);
        if (!canWriteSomeFlag) {
            return false;
        }
        if (flags.contains(Flags.Flag.SEEN) && !myRights.contains(Right.WriteSeenFlag)) {
            return false;
        }
        if (flags.contains(Flags.Flag.DELETED) && !myRights.contains(Right.DeleteMessages)) {
            return false;
        }
        boolean hasOtherFlagChanges = flags.getUserFlags().length > 0
            || flags.contains(Flags.Flag.FLAGGED)
            || flags.contains(Flags.Flag.DRAFT)
            || flags.contains(Flags.Flag.ANSWERED)
            || flags.contains(Flags.Flag.RECENT);
        return !hasOtherFlagChanges || myRights.contains(Right.Write);
    }

    @Override
    public Set<MessageId> accessibleMessages(Collection<MessageId> messageIds, MailboxSession mailboxSession) {
        return accessibleMessagesReactive(messageIds, mailboxSession).block();
    }

    @Override
    public Mono<Set<MessageId>> accessibleMessagesReactive(Collection<MessageId> messageIds, MailboxSession mailboxSession) {
        MessageIdMapper messageIdMapper = mailboxSessionMapperFactory.getMessageIdMapper(mailboxSession);
        return Flux.fromIterable(messageIds)
            .flatMap(messageIdMapper::findMetadata, DEFAULT_CONCURRENCY)
            .collect(ImmutableList.toImmutableList())
            .flatMap(idList -> getAllowedMailboxIds(mailboxSession, idList.stream()
                .map(id -> id.getComposedMessageId().getMailboxId()), Right.Read)
                .map(allowedMailboxIds -> idList.stream()
                    .filter(id -> allowedMailboxIds.contains(id.getComposedMessageId().getMailboxId()))
                    .map(id -> id.getComposedMessageId().getMessageId())
                    .collect(ImmutableSet.toImmutableSet())));
    }

    @Override
    public List<MessageResult> getMessages(Collection<MessageId> messageIds, FetchGroup fetchGroup, MailboxSession mailboxSession) {
        return getMessagesReactive(messageIds, fetchGroup, mailboxSession)
            .collectList()
            .block();
    }

    @Override
    public Flux<MessageResult> getMessagesReactive(Collection<MessageId> messageIds, FetchGroup fetchGroup, MailboxSession mailboxSession) {
        MessageIdMapper messageIdMapper = mailboxSessionMapperFactory.getMessageIdMapper(mailboxSession);

        MessageMapper.FetchType fetchType = FetchGroupConverter.getFetchType(fetchGroup);
        boolean delayError = false;
        int prefetch = 1;
        Function<MailboxId, Mono<Boolean>> canRead = cachedReadRight(mailboxSession);
        return messageIdMapper.findReactive(messageIds, fetchType)
            .filterWhen(message -> canRead.apply(message.getMailboxId()), DEFAULT_CONCURRENCY)
            .publishOn(forFetchType(fetchType), delayError, prefetch)
            .map(Throwing.function(messageResultConverter(fetchGroup)).sneakyThrow());
    }

    private Scheduler forFetchType(MessageMapper.FetchType fetchType) {
        if (fetchType == MessageMapper.FetchType.FULL) {
            return Schedulers.parallel();
        }
        return Schedulers.immediate();
    }

    @Override
    public Publisher<ComposedMessageIdWithMetaData> messagesMetadata(Collection<MessageId> ids, MailboxSession session) {
        MessageIdMapper messageIdMapper = mailboxSessionMapperFactory.getMessageIdMapper(session);
        int concurrency = 4;
        Function<MailboxId, Mono<Boolean>> canRead = cachedReadRight(session);
        return Flux.fromIterable(ids)
            .flatMap(messageIdMapper::findMetadata, concurrency)
            .filterWhen(metaData -> canRead.apply(metaData.getComposedMessageId().getMailboxId()), DEFAULT_CONCURRENCY);
    }

    // Unlike groupBy + filterWhen, never leaves rejected elements buffered: those would stall the Flux once the groupBy prefetch is reached
    private Function<MailboxId, Mono<Boolean>> cachedReadRight(MailboxSession session) {
        Function<MailboxId, Mono<Boolean>> hasReadRight = hasRightsOnMailboxReactive(session, Right.Read);
        Map<MailboxId, Mono<Boolean>> rightsByMailbox = new ConcurrentHashMap<>();
        return mailboxId -> rightsByMailbox.computeIfAbsent(mailboxId, id -> hasReadRight.apply(id).cache());
    }

    private Mono<ImmutableSet<MailboxId>> getAllowedMailboxIds(MailboxSession mailboxSession, Stream<MailboxId> idList, Right... rights) {
        return Flux.fromStream(idList)
            .distinct()
            .filterWhen(hasRightsOnMailboxReactive(mailboxSession, rights), DEFAULT_CONCURRENCY)
            .collect(ImmutableSet.toImmutableSet());
    }

    @Override
    public DeleteResult delete(MessageId messageId, List<MailboxId> mailboxIds, MailboxSession mailboxSession) throws MailboxException {
        return MailboxReactorUtils.block(deleteReactive(ImmutableList.of(messageId), mailboxIds, mailboxSession));
    }

    @Override
    public Mono<DeleteResult> deleteReactive(List<MessageId> messageIds, List<MailboxId> mailboxIds, MailboxSession mailboxSession) {
        MessageIdMapper messageIdMapper = mailboxSessionMapperFactory.getMessageIdMapper(mailboxSession);

        return assertRightsOnMailboxIds(mailboxIds, mailboxSession, Right.DeleteMessages, Right.PerformExpunge)
            .then(messageIdMapper.findReactive(messageIds, MessageMapper.FetchType.METADATA)
                .filter(inMailboxes(mailboxIds))
                .collectList())
            .flatMap(messageList -> {
                Set<MessageId> found = messageList.stream()
                    .map(Message::getMessageId)
                    .collect(ImmutableSet.toImmutableSet());
                Set<MessageId> notFound = Sets.difference(ImmutableSet.copyOf(messageIds), found);

                DeleteResult result = DeleteResult.builder()
                    .addDestroyed(found)
                    .addNotFound(notFound)
                    .build();


                if (!messageList.isEmpty()) {
                    return deleteWithPreHooks(messageIdMapper, messageList, mailboxSession)
                        .thenReturn(result);
                }
                return Mono.just(result);
            });
    }

    @Override
    public Mono<DeleteResult> delete(Set<MessageId> messageIds, MailboxSession mailboxSession) {
        MessageIdMapper messageIdMapper = mailboxSessionMapperFactory.getMessageIdMapper(mailboxSession);

        return messageIdMapper.findReactive(messageIds, MessageMapper.FetchType.METADATA)
            .collectList()
            .flatMap(messageList ->
                getAllowedMailboxIds(mailboxSession,
                    messageList
                        .stream()
                        .map(MailboxMessage::getMailboxId),
                    Right.DeleteMessages, Right.PerformExpunge)
                .flatMap(allowedMailboxIds -> deleteInAllowedMailboxes(messageIds, mailboxSession, messageIdMapper, messageList, allowedMailboxIds)));
    }

    private Mono<DeleteResult> deleteInAllowedMailboxes(Set<MessageId> messageIds, MailboxSession mailboxSession, MessageIdMapper messageIdMapper, List<MailboxMessage> messageList, ImmutableSet<MailboxId> allowedMailboxIds) {
        List<MailboxMessage> accessibleMessages = messageList.stream()
            .filter(message -> allowedMailboxIds.contains(message.getMailboxId()))
            .collect(ImmutableList.toImmutableList());
        ImmutableSet<MessageId> accessibleMessageIds = accessibleMessages.stream()
            .map(MailboxMessage::getMessageId)
            .distinct()
            .collect(ImmutableSet.toImmutableSet());
        Sets.SetView<MessageId> nonAccessibleMessages = Sets.difference(ImmutableSet.copyOf(messageIds), accessibleMessageIds);

        return deleteWithPreHooks(messageIdMapper, accessibleMessages, mailboxSession)
            .thenReturn(DeleteResult.builder()
                .addDestroyed(accessibleMessageIds)
                .addNotFound(nonAccessibleMessages)
                .build());
    }

    private Mono<Void> deleteWithPreHooks(MessageIdMapper messageIdMapper, List<MailboxMessage> messageList, MailboxSession mailboxSession) {
        ImmutableMap<MetadataWithMailboxId, MessageMetaData> metadataWithMailbox = messageList.stream()
            .collect(ImmutableMap.toImmutableMap(
                message -> MetadataWithMailboxId.from(message.metaData(), message.getMailboxId()),
                MailboxMessage::metaData));

        return preDeletionHooks.runHooks(PreDeletionHook.DeleteOperation.from(metadataWithMailbox.keySet().asList()))
            .then(delete(messageIdMapper, messageList, mailboxSession, metadataWithMailbox));
    }

    private Mono<Void> delete(MessageIdMapper messageIdMapper, List<MailboxMessage> messageList, MailboxSession mailboxSession, Map<MetadataWithMailboxId, MessageMetaData> metadataWithMailbox) {
        MailboxMapper mailboxMapper = mailboxSessionMapperFactory.getMailboxMapper(mailboxSession);

        ImmutableListMultimap<MailboxId, MessageMetaData> actualDeletion = metadataWithMailbox.entrySet().stream()
            .collect(ImmutableListMultimap.toImmutableListMultimap(
                e -> e.getKey().getMailboxId(),
                Map.Entry::getValue));

        return messageIdMapper.deleteReactive(
            messageList.stream()
                .collect(ImmutableListMultimap.toImmutableListMultimap(
                    Message::getMessageId,
                    MailboxMessage::getMailboxId)))
            .then(
                Flux.fromIterable(actualDeletion.asMap().entrySet())
                    .flatMap(metadataWithMailboxId -> raiseHighestModSeq(metadataWithMailboxId.getKey(), mailboxSession)
                        .then(mailboxMapper.findMailboxById(metadataWithMailboxId.getKey()))
                        .flatMap(mailbox -> eventBus.dispatch(EventFactory.expunged()
                                .randomEventId()
                                .mailboxSession(mailboxSession)
                                .mailbox(mailbox)
                                .addMetaData(metadataWithMailboxId.getValue())
                                .build(),
                            new MailboxIdRegistrationKey(metadataWithMailboxId.getKey()))), DEFAULT_CONCURRENCY)
                    .then());
    }

    @Override
    public void setInMailboxes(MessageId messageId, Collection<MailboxId> targetMailboxIds, MailboxSession mailboxSession) throws MailboxException {
        MailboxReactorUtils.block(setInMailboxesReactive(messageId, targetMailboxIds, mailboxSession));
    }

    @Override
    public Mono<Void> setInMailboxesReactive(MessageId messageId, Collection<MailboxId> targetMailboxIds, MailboxSession mailboxSession) {
        return setInMailboxesWithoutEventPublishing(messageId, targetMailboxIds, mailboxSession)
            .collectList()
            .flatMap(eventBus::dispatch);
    }

    private Flux<EventWithRegistrationKey> setInMailboxesWithoutEventPublishing(MessageId messageId, Collection<MailboxId> targetMailboxIds, MailboxSession mailboxSession) {
        return findRelatedMailboxMessages(messageId, mailboxSession)
            .flatMapMany(currentMailboxMessages -> messageMovesWithMailbox(MessageMoves.builder()
                .targetMailboxIds(targetMailboxIds)
                .previousMailboxIds(toMailboxIds(currentMailboxMessages))
                .build(), mailboxSession)
                .flatMapMany(Throwing.<MessageMovesWithMailbox, Flux<EventWithRegistrationKey>>function(messageMove -> {
                    MessageMovesWithMailbox refined = messageMove.filterPrevious(hasRightsOnMailbox(mailboxSession, Right.Read));

                    if (messageMove.getPreviousMailboxes().isEmpty()) {
                        LOGGER.info("Tried to access {} not accessible for {}", messageId, mailboxSession.getUser().asString());
                        return Flux.empty();
                    }
                    if (refined.getPreviousMailboxes().isEmpty()) {
                        MailboxPath unreadablePreviousMailbox = messageMove.getPreviousMailboxes().iterator().next().generateAssociatedPath();
                        return Flux.error(() -> new MailboxNotFoundException(unreadablePreviousMailbox));
                    }
                    if (refined.isChange()) {
                        return applyMessageMoves(mailboxSession, messagesInPreviousMailboxes(currentMailboxMessages, refined), refined);
                    }
                    return Flux.empty();
                }).sneakyThrow()));
    }

    private List<MailboxMessage> messagesInPreviousMailboxes(List<MailboxMessage> messages, MessageMovesWithMailbox messageMoves) {
        // The copies in mailboxes the user cannot read must not be used as a template for the new copies
        ImmutableSet<MailboxId> previousMailboxIds = messageMoves.getPreviousMailboxes().stream()
            .map(Mailbox::getMailboxId)
            .collect(ImmutableSet.toImmutableSet());
        return messages.stream()
            .filter(message -> previousMailboxIds.contains(message.getMailboxId()))
            .collect(ImmutableList.toImmutableList());
    }

    @Override
    public Publisher<Void> updateEmail(MessageId messageId, List<MailboxId> targetMailboxIds, Flags newState, MessageManager.FlagsUpdateMode replace, MailboxSession mailboxSession) {
        return Flux.concat(
                setInMailboxesWithoutEventPublishing(messageId, targetMailboxIds, mailboxSession),
                setFlagsReactiveWithoutEventPublishing(newState, replace, messageId, targetMailboxIds, mailboxSession))
            .collectList()
            .flatMap(eventBus::dispatch);
    }

    @Override
    public Publisher<Void> updateEmail(MessageId messageId, List<MailboxId> targetMailboxIds, Flags flagsToAdd, Flags flagsToRemove, MailboxSession mailboxSession) {
        return Flux.concat(
                setInMailboxesWithoutEventPublishing(messageId, targetMailboxIds, mailboxSession),
                updateFlagsIfAnyWithoutEventPublishing(flagsToRemove, MessageManager.FlagsUpdateMode.REMOVE, messageId, targetMailboxIds, mailboxSession),
                updateFlagsIfAnyWithoutEventPublishing(flagsToAdd, MessageManager.FlagsUpdateMode.ADD, messageId, targetMailboxIds, mailboxSession))
            .collectList()
            .flatMap(eventBus::dispatch);
    }

    private Flux<EventWithRegistrationKey> updateFlagsIfAnyWithoutEventPublishing(Flags flags, MessageManager.FlagsUpdateMode updateMode, MessageId messageId, List<MailboxId> mailboxIds, MailboxSession mailboxSession) {
        if (flags.getSystemFlags().length == 0 && flags.getUserFlags().length == 0) {
            return Flux.empty();
        }
        return setFlagsReactiveWithoutEventPublishing(flags, updateMode, messageId, mailboxIds, mailboxSession);
    }

    public Mono<Void> setInMailboxesNoCheck(MessageId messageId, MailboxId targetMailboxId, MailboxSession mailboxSession) {
        return findRelatedMailboxMessages(messageId, mailboxSession)
            .flatMap(currentMailboxMessages -> messageMovesWithMailbox(MessageMoves.builder()
                .targetMailboxIds(targetMailboxId)
                .previousMailboxIds(toMailboxIds(currentMailboxMessages))
                .build(), mailboxSession)
                .flatMapMany(messageMove -> {
                    if (messageMove.isChange()) {
                        return applyMessageMoveNoMailboxChecks(mailboxSession, currentMailboxMessages, messageMove);
                    }
                    return Flux.empty();
                })
                .collectList()
                .flatMap(eventBus::dispatch));
    }

    private Mono<List<MailboxMessage>> findRelatedMailboxMessages(MessageId messageId, MailboxSession mailboxSession) {
        MessageIdMapper messageIdMapper = mailboxSessionMapperFactory.getMessageIdMapper(mailboxSession);

        return messageIdMapper.findReactive(ImmutableList.of(messageId), MessageMapper.FetchType.METADATA)
            .collect(ImmutableList.toImmutableList());
    }

    private Flux<EventWithRegistrationKey> applyMessageMoves(MailboxSession mailboxSession, List<MailboxMessage> currentMailboxMessages, MessageMovesWithMailbox messageMoves) throws MailboxNotFoundException {
        assertRightsOnMailboxes(messageMoves.addedMailboxes(), mailboxSession, Right.Insert);
        assertRightsOnMailboxes(messageMoves.removedMailboxes(), mailboxSession, Right.DeleteMessages, Right.PerformExpunge);
        assertRightsOnMailboxes(messageMoves.getTargetMailboxes(), mailboxSession, Right.Read);

        return applyMessageMoveNoMailboxChecks(mailboxSession, currentMailboxMessages, messageMoves);
    }

    private Flux<EventWithRegistrationKey> applyMessageMoveNoMailboxChecks(MailboxSession mailboxSession, List<MailboxMessage> currentMailboxMessages, MessageMovesWithMailbox messageMoves) {
        Optional<MailboxMessage> mailboxMessage = currentMailboxMessages.stream().findAny();

        if (mailboxMessage.isEmpty()) {
            return Flux.error(new MailboxNotFoundException("can't load message"));
        }
        List<Pair<MailboxMessage, Mailbox>> messagesToRemove = currentMailboxMessages.stream()
            .flatMap(message -> messageMoves.removedMailboxes()
                .stream()
                .filter(mailbox -> mailbox.getMailboxId().equals(message.getMailboxId()))
                .map(mailbox -> Pair.of(message, mailbox)))
            .collect(ImmutableList.toImmutableList());

        return validateQuota(messageMoves, mailboxMessage.get())
            .thenMany(Flux.concat(
                addMessageToMailboxes(mailboxMessage.get(), messageMoves, mailboxSession),
                expungeMessageFromMailboxes(mailboxMessage.get().getMessageId(), messagesToRemove, mailboxSession, messageMoves),
                Flux.just(new EventWithRegistrationKey(EventFactory.moved()
                    .session(mailboxSession)
                    .messageMoves(messageMoves.asMessageMoves())
                    .messageId(mailboxMessage.get().getMessageId())
                    .build(),
                    messageMoves.impactedMailboxes()
                        .map(Mailbox::getMailboxId)
                        .map(MailboxIdRegistrationKey::new)
                        .collect(ImmutableSet.toImmutableSet())))));
    }

    private Flux<EventWithRegistrationKey> expungeMessageFromMailboxes(MessageId messageId, List<Pair<MailboxMessage, Mailbox>> messages, MailboxSession mailboxSession, MessageMovesWithMailbox messageMoves) {
        if (messages.isEmpty()) {
            return Flux.empty();
        }

        MessageIdMapper messageIdMapper = mailboxSessionMapperFactory.getMessageIdMapper(mailboxSession);

        ImmutableList<MailboxId> mailboxIds = messages.stream()
            .map(pair -> pair.getRight().getMailboxId())
            .collect(ImmutableList.toImmutableList());

        return Mono.from(messageIdMapper.deleteReactive(messageId, mailboxIds))
            .thenMany(Flux.fromIterable(mailboxIds)
                .distinct()
                .concatMap(mailboxId -> raiseHighestModSeq(mailboxId, mailboxSession)))
            .thenMany(Flux.fromIterable(messages)
                .map(message -> expungedEvent(message, mailboxSession, messageMoves)));
    }

    private EventWithRegistrationKey expungedEvent(Pair<MailboxMessage, Mailbox> message, MailboxSession mailboxSession, MessageMovesWithMailbox messageMoves) {
        EventFactory.ExpungedFinalStage.Builder eventBuilder = EventFactory.expunged()
            .randomEventId()
            .mailboxSession(mailboxSession)
            .mailbox(message.getRight())
            .addMetaData(message.getLeft().metaData());
        if (isSingleMove(messageMoves)) {
            eventBuilder.movedTo(messageMoves.addedMailboxes().iterator().next().getMailboxId());
        }
        return new EventWithRegistrationKey(eventBuilder.build(), ImmutableSet.of(new MailboxIdRegistrationKey(message.getRight().getMailboxId())));
    }

    private Mono<EventWithRegistrationKey> flagsChangedEvent(MailboxSession mailboxSession, MailboxId mailboxId, ImmutableList<UpdatedFlags> updatedFlags, List<Mailbox> knownMailboxes) {
        return knownMailboxes.stream()
            .filter(knownMailbox -> knownMailbox.getMailboxId().equals(mailboxId))
            .findFirst()
            .map(Mono::just)
            .orElseGet(() -> mailboxSessionMapperFactory.getMailboxMapper(mailboxSession).findMailboxById(mailboxId))
            .map(mailbox -> new EventWithRegistrationKey(EventFactory.flagsUpdated()
                .randomEventId()
                .mailboxSession(mailboxSession)
                .mailbox(mailbox)
                .updatedFlags(updatedFlags)
                .build(), ImmutableSet.of(new MailboxIdRegistrationKey(mailboxId))));
    }

    private Mono<Void> validateQuota(MessageMovesWithMailbox messageMoves, MailboxMessage mailboxMessage) {
        Map<QuotaRoot, Integer> messageCountByQuotaRoot = buildMapQuotaRoot(messageMoves);

        return Flux.fromIterable(messageCountByQuotaRoot.entrySet())
            .filter(entry -> entry.getValue() > 0)
            .flatMap(entry -> Mono.from(quotaManager.getQuotasReactive(entry.getKey()))
                .map(quotas -> new QuotaChecker(quotas, entry.getKey()))
                .handle((quotaChecker, sink) -> {
                    Integer additionalCopyCount = entry.getValue();
                    long additionalOccupiedSpace = additionalCopyCount * mailboxMessage.getFullContentOctets();
                    try {
                        quotaChecker.tryAddition(additionalCopyCount, additionalOccupiedSpace);
                    } catch (OverQuotaException e) {
                        sink.error(e);
                    }
                }))
            .then();
    }

    private Map<QuotaRoot, Integer> buildMapQuotaRoot(MessageMovesWithMailbox messageMoves) {
        try {
            Map<QuotaRoot, Integer> messageCountByQuotaRoot = new HashMap<>();
            for (Mailbox mailbox : messageMoves.addedMailboxes()) {
                QuotaRoot quotaRoot = quotaRootResolver.getQuotaRoot(mailbox);
                int currentCount = Optional.ofNullable(messageCountByQuotaRoot.get(quotaRoot))
                    .orElse(0);
                messageCountByQuotaRoot.put(quotaRoot, currentCount + 1);
            }
            for (Mailbox mailbox : messageMoves.removedMailboxes()) {
                QuotaRoot quotaRoot = quotaRootResolver.getQuotaRoot(mailbox);
                int currentCount = Optional.ofNullable(messageCountByQuotaRoot.get(quotaRoot))
                    .orElse(0);
                messageCountByQuotaRoot.put(quotaRoot, currentCount - 1);
            }
            return messageCountByQuotaRoot;
        } catch (MailboxException e) {
            throw new RuntimeException(e);
        }
    }

    private Flux<EventWithRegistrationKey> addMessageToMailboxes(MailboxMessage mailboxMessage, MessageMovesWithMailbox messageMoves, MailboxSession mailboxSession) {
        MessageIdMapper messageIdMapper = mailboxSessionMapperFactory.getMessageIdMapper(mailboxSession);

        return Flux.fromIterable(messageMoves.addedMailboxes())
            .flatMap(Throwing.<Mailbox, Mono<EventWithRegistrationKey>>function(mailbox -> {
                MailboxACL.Rfc4314Rights myRights = rightManager.myRights(mailbox, mailboxSession);
                MailboxMessage copy = mailboxMessage.copy(mailbox);
                Flags flags = mailboxMessage.createFlags();
                flags.remove(StoreMessageManager.flagsNotAllowedToSet(flags, myRights));
                flags.remove(TooManyUserFlagsException.exceedingUserFlags(flags));
                copy.setFlags(markRecent(flags, StoreMessageManager.HANDLE_RECENT));

                return save(messageIdMapper, copy, mailbox, mailboxSession)
                    .map(metadata -> addedEvent(mailboxSession, mailbox, metadata, messageMoves));
            }).sneakyThrow());
    }

    /**
     * RFC 3501 section 6.4.7: a copy is \Recent, as the range copies and moves of the mappers, unless the deployment
     * turned the \Recent handling off, as for APPEND.
     */
    @VisibleForTesting
    static Flags markRecent(Flags flags, boolean handleRecent) {
        if (handleRecent) {
            flags.add(Flags.Flag.RECENT);
        }
        return flags;
    }

    private EventWithRegistrationKey addedEvent(MailboxSession mailboxSession, Mailbox mailbox, MessageMetaData messageMetaData, MessageMovesWithMailbox messageMoves) {
        EventFactory.AddedFinalStage.Builder appended = EventFactory.added()
            .randomEventId()
            .mailboxSession(mailboxSession)
            .mailbox(mailbox)
            .addMetaData(messageMetaData)
            .isDelivery(!IS_DELIVERY)
            .isAppended(!IS_APPENDED);
        if (isSingleMove(messageMoves)) {
            appended.movedFrom(messageMoves.removedMailboxes().iterator().next().getMailboxId());
        }
        return new EventWithRegistrationKey(appended.build(), ImmutableSet.of(new MailboxIdRegistrationKey(mailbox.getMailboxId())));
    }

    /**
     * RFC 7162: an expunge is a change of the mailbox, its HIGHESTMODSEQ needs to grow.
     */
    private Mono<Void> raiseHighestModSeq(MailboxId mailboxId, MailboxSession mailboxSession) {
        return mailboxSessionMapperFactory.getModSeqProvider(mailboxSession).nextModSeqReactive(mailboxId)
            .then()
            // The messages are gone already: the expunged event still needs to be dispatched
            .onErrorResume(e -> {
                LOGGER.warn("Could not raise the HIGHESTMODSEQ of mailbox {} after removing messages", mailboxId.serialize(), e);
                return Mono.empty();
            });
    }

    private boolean isSingleMove(MessageMovesWithMailbox messageMoves) {
        return messageMoves.addedMailboxes().size() == 1 && messageMoves.removedMailboxes().size() == 1;
    }

    private Mono<MessageMetaData> save(MessageIdMapper messageIdMapper, MailboxMessage mailboxMessage,
                                       Mailbox mailbox, MailboxSession mailboxSession) {
        return Mono.zip(
                mailboxSessionMapperFactory.getModSeqProvider(mailboxSession).nextModSeqReactive(mailbox.getMailboxId()),
                mailboxSessionMapperFactory.getUidProvider(mailboxSession).nextUidReactive(mailbox.getMailboxId()))
            .flatMap(modSeqAndUid -> {
                mailboxMessage.setModSeq(modSeqAndUid.getT1());
                mailboxMessage.setUid(modSeqAndUid.getT2());

                return messageIdMapper.copyInMailboxReactive(mailboxMessage, mailbox)
                    .thenReturn(mailboxMessage.metaData());
            });
    }

    private ThrowingFunction<MailboxMessage, MessageResult> messageResultConverter(FetchGroup fetchGroup) {
        return input -> ResultUtils.loadMessageResult(input, fetchGroup);
    }

    private Predicate<MailboxMessage> inMailboxes(Collection<MailboxId> mailboxIds) {
        return mailboxMessage -> mailboxIds.contains(mailboxMessage.getMailboxId());
    }

    private Function<MailboxId, Mono<Boolean>> hasRightsOnMailboxReactive(MailboxSession session, Right... rights) {
        return mailboxId -> Mono.from(rightManager.myRights(mailboxId, session))
            .map(myRights -> myRights.contains(rights))
            .onErrorResume(any -> Mono.just(false));
    }

    private Predicate<Mailbox> hasRightsOnMailbox(MailboxSession session, Right... rights) {
        return mailbox -> rightManager.myRights(mailbox, session).contains(rights);
    }

    private Mono<Void> assertRightsOnMailboxIds(Collection<MailboxId> mailboxIds, MailboxSession mailboxSession, Right... rights) {
        return Flux.fromIterable(mailboxIds)
            .filterWhen(hasRightsOnMailboxReactive(mailboxSession, rights).andThen(result -> result.map(FunctionalUtils.negate())), DEFAULT_CONCURRENCY)
            .next()
            .flatMap(mailboxForbidden -> {
                LOGGER.info("Mailbox with Id {} does not belong to {}", mailboxForbidden, mailboxSession.getUser().asString());
                return Mono.error(new MailboxNotFoundException(mailboxForbidden));
            })
            .then();
    }

    private void assertRightsOnMailboxes(Collection<Mailbox> mailboxes, MailboxSession mailboxSession, Right... rights) throws MailboxNotFoundException {
        Optional<Mailbox> firstForbiddenMailbox = mailboxes.stream()
            .filter(Predicate.not(hasRightsOnMailbox(mailboxSession, rights)))
            .findFirst();

        if (firstForbiddenMailbox.isPresent()) {
            MailboxId mailboxId = firstForbiddenMailbox.get().getMailboxId();
            LOGGER.info("Mailbox with Id {} does not belong to {}", mailboxId, mailboxSession.getUser().asString());
            throw new MailboxNotFoundException(firstForbiddenMailbox.get().generateAssociatedPath());
        }
    }

    private Mono<MessageMovesWithMailbox> messageMovesWithMailbox(MessageMoves messageMoves, MailboxSession session) {
        MailboxMapper mailboxMapper = mailboxSessionMapperFactory.getMailboxMapper(session);

        Mono<List<Mailbox>> target = Flux.fromIterable(messageMoves.getTargetMailboxIds())
            .flatMap(mailboxMapper::findMailboxById, DEFAULT_CONCURRENCY)
            .collect(ImmutableList.toImmutableList());
        Mono<List<Mailbox>> previous = Flux.fromIterable(messageMoves.getPreviousMailboxIds())
            .flatMap(mailboxMapper::findMailboxById, DEFAULT_CONCURRENCY)
            .collect(ImmutableList.toImmutableList());

        return target.zipWith(previous)
            .map(tuple -> MessageMovesWithMailbox.builder()
                .targetMailboxes(tuple.getT1())
                .previousMailboxes(tuple.getT2())
                .build());
    }
}
