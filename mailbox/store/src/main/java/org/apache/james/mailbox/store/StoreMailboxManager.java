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

import static org.apache.james.mailbox.store.MailboxReactorUtils.block;
import static org.apache.james.mailbox.store.mail.AbstractMessageMapper.UNLIMITED;

import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import jakarta.inject.Inject;

import org.apache.james.core.Username;
import org.apache.james.core.quota.QuotaCountUsage;
import org.apache.james.core.quota.QuotaSizeUsage;
import org.apache.james.events.EventBus;
import org.apache.james.mailbox.Authorizator;
import org.apache.james.mailbox.MailboxAnnotationManager;
import org.apache.james.mailbox.MailboxCountLimit;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxPathLocker;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MetadataWithMailboxId;
import org.apache.james.mailbox.SessionProvider;
import org.apache.james.mailbox.events.MailboxIdRegistrationKey;
import org.apache.james.mailbox.exception.InboxAlreadyCreated;
import org.apache.james.mailbox.exception.InsufficientRightsException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxExistsException;
import org.apache.james.mailbox.exception.MailboxNameException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.OverQuotaException;
import org.apache.james.mailbox.exception.TooLongMailboxNameException;
import org.apache.james.mailbox.exception.TooManyMailboxesException;
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.extension.PreDeletionHook;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.MailboxAnnotation;
import org.apache.james.mailbox.model.MailboxAnnotationKey;
import org.apache.james.mailbox.model.MailboxConstants;
import org.apache.james.mailbox.model.MailboxCounters;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxMetaData;
import org.apache.james.mailbox.model.MailboxMetaData.Selectability;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MessageId.Factory;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.MultimailboxesSearchQuery;
import org.apache.james.mailbox.model.QuotaOperation;
import org.apache.james.mailbox.model.QuotaRoot;
import org.apache.james.mailbox.model.SearchOptions;
import org.apache.james.mailbox.model.ThreadId;
import org.apache.james.mailbox.model.UidValidity;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.model.search.PrefixedWildcard;
import org.apache.james.mailbox.quota.QuotaManager;
import org.apache.james.mailbox.quota.QuotaRootResolver;
import org.apache.james.mailbox.store.event.EventFactory;
import org.apache.james.mailbox.store.mail.MailboxMapper;
import org.apache.james.mailbox.store.mail.MessageMapper;
import org.apache.james.mailbox.store.mail.ThreadIdGuessingAlgorithm;
import org.apache.james.mailbox.store.mail.model.MailboxMessage;
import org.apache.james.mailbox.store.mail.model.impl.MessageParser;
import org.apache.james.mailbox.store.quota.QuotaChecker;
import org.apache.james.mailbox.store.quota.QuotaComponents;
import org.apache.james.mailbox.store.search.MessageSearchIndex;
import org.apache.james.mailbox.store.user.SubscriptionMapper;
import org.apache.james.mailbox.store.user.model.Subscription;
import org.apache.james.util.AuditTrail;
import org.apache.james.util.FunctionalUtils;
import org.apache.james.util.ReactorUtils;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Lists;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import reactor.util.retry.RetryBackoffSpec;

/**
 * This base class of an {@link MailboxManager} implementation provides a high-level api for writing your own
 * {@link MailboxManager} implementation. If you plan to write your own {@link MailboxManager} its most times so easiest
 * to extend just this class or use it directly.
 * <p/>
 * If you need a more low-level api just implement {@link MailboxManager} directly
 */
public class StoreMailboxManager implements MailboxManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(StoreMailboxManager.class);
    public static final char SQL_WILDCARD_CHAR = '%';
    public static final EnumSet<MessageCapabilities> DEFAULT_NO_MESSAGE_CAPABILITIES = EnumSet.noneOf(MessageCapabilities.class);
    public static final int MAX_ATTEMPTS = 3;
    public static final Duration MIN_BACKOFF = Duration.ofMillis(100);
    public static final RetryBackoffSpec RETRY_BACKOFF_SPEC = Retry.backoff(MAX_ATTEMPTS, MIN_BACKOFF);
    private static final int LOW_CONCURRENCY = 2;

    private enum CreateParents {
        YES,
        NO
    }

    private final StoreRightManager storeRightManager;
    private final EventBus eventBus;
    private final MailboxSessionMapperFactory mailboxSessionMapperFactory;
    private final MailboxAnnotationManager annotationManager;
    private final MailboxPathLocker locker;
    private final MessageParser messageParser;
    private final Factory messageIdFactory;
    private final SessionProvider sessionProvider;
    private final QuotaManager quotaManager;
    private final QuotaRootResolver quotaRootResolver;
    private final QuotaComponents quotaComponents;
    private final MessageSearchIndex index;
    private final PreDeletionHooks preDeletionHooks;
    protected final MailboxManagerConfiguration configuration;
    private final ThreadIdGuessingAlgorithm threadIdGuessingAlgorithm;
    private final Clock clock;
    private MailboxCountLimit mailboxCountLimit = MailboxCountLimit.CONFIGURED;

    @Inject
    public StoreMailboxManager(MailboxSessionMapperFactory mailboxSessionMapperFactory, SessionProvider sessionProvider,
                               MailboxPathLocker locker, MessageParser messageParser,
                               Factory messageIdFactory, MailboxAnnotationManager annotationManager,
                               EventBus eventBus, StoreRightManager storeRightManager,
                               QuotaComponents quotaComponents, MessageSearchIndex searchIndex, MailboxManagerConfiguration configuration,
                               PreDeletionHooks preDeletionHooks, ThreadIdGuessingAlgorithm threadIdGuessingAlgorithm, Clock clock) {
        Preconditions.checkNotNull(eventBus);
        Preconditions.checkNotNull(mailboxSessionMapperFactory);

        this.annotationManager = annotationManager;
        this.sessionProvider = sessionProvider;
        this.locker = locker;
        this.mailboxSessionMapperFactory = mailboxSessionMapperFactory;
        this.messageParser = messageParser;
        this.messageIdFactory = messageIdFactory;
        this.eventBus = eventBus;
        this.storeRightManager = storeRightManager;
        this.quotaRootResolver = quotaComponents.getQuotaRootResolver();
        this.quotaManager = quotaComponents.getQuotaManager();
        this.quotaComponents = quotaComponents;
        this.index = searchIndex;
        this.configuration = configuration;
        this.preDeletionHooks = preDeletionHooks;
        this.threadIdGuessingAlgorithm = threadIdGuessingAlgorithm;
        this.clock = clock;
    }

    @VisibleForTesting
    public void setMailboxCountLimit(MailboxCountLimit limit) {
        mailboxCountLimit = limit;
    }

    public QuotaComponents getQuotaComponents() {
        return quotaComponents;
    }

    @Override
    public Factory getMessageIdFactory() {
        return messageIdFactory;
    }

    public SessionProvider getSessionProvider() {
        return sessionProvider;
    }

    @Override
    public EnumSet<MailboxCapabilities> getSupportedMailboxCapabilities() {
        return EnumSet.noneOf(MailboxCapabilities.class);
    }

    @Override
    public EnumSet<MessageCapabilities> getSupportedMessageCapabilities() {
        return DEFAULT_NO_MESSAGE_CAPABILITIES;
    }

    @Override
    public EnumSet<SearchCapabilities> getSupportedSearchCapabilities() {
        return index.getSupportedCapabilities(getSupportedMessageCapabilities());
    }

    /**
     * Return the {@link EventBus} which is used by this {@link MailboxManager}
     *
     * @return delegatingListener
     */
    public EventBus getEventBus() {
        return eventBus;
    }

    /**
     * Return the {@link MessageSearchIndex} used by this {@link MailboxManager}
     */
    protected MessageSearchIndex getMessageSearchIndex() {
        return index;
    }

    /**
     * Return the {@link MailboxSessionMapperFactory} used by this {@link MailboxManager}
     */
    public MailboxSessionMapperFactory getMapperFactory() {
        return mailboxSessionMapperFactory;
    }

    protected MailboxPathLocker getLocker() {
        return locker;
    }

    protected StoreRightManager getStoreRightManager() {
        return storeRightManager;
    }

    protected MessageParser getMessageParser() {
        return messageParser;
    }

    protected PreDeletionHooks getPreDeletionHooks() {
        return preDeletionHooks;
    }

    public ThreadIdGuessingAlgorithm getThreadIdGuessingAlgorithm() {
        return threadIdGuessingAlgorithm;
    }

    public Clock getClock() {
        return clock;
    }

    @Override
    public MailboxSession createSystemSession(Username userName) {
        return sessionProvider.createSystemSession(userName);
    }

    @Override
    public AuthorizationStep authenticate(Username givenUserid, String passwd) {
        return sessionProvider.authenticate(givenUserid, passwd);
    }

    @Override
    public SessionProvider withExtraAuthorizator(Authorizator authorizator) {
        return sessionProvider.withExtraAuthorizator(authorizator);
    }

    @Override
    public AuthorizationStep authenticate(Username givenUserid) {
        return sessionProvider.authenticate(givenUserid);
    }

    /**
     * Create a {@link MailboxManager} for the given Mailbox. By default this will return a {@link StoreMessageManager}. If
     * your implementation needs something different, just override this method
     *
     * @return storeMailbox
     */
    protected StoreMessageManager createMessageManager(Mailbox mailbox, MailboxSession session) throws MailboxException {
        return new StoreMessageManager(DEFAULT_NO_MESSAGE_CAPABILITIES, getMapperFactory(), getMessageSearchIndex(), getEventBus(),
            getLocker(), mailbox, quotaManager,
            getQuotaComponents().getQuotaRootResolver(), configuration.getBatchSizes(),
            getStoreRightManager(), preDeletionHooks, new MessageStorer.WithoutAttachment(mailboxSessionMapperFactory, messageIdFactory, new MessageFactory.StoreMessageFactory(), threadIdGuessingAlgorithm, clock));
    }

    @Override
    public MessageManager getMailbox(MailboxPath mailboxPath, MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(getMailboxReactive(mailboxPath, session));
    }

    @Override
    public Mono<MessageManager> getMailboxReactive(MailboxPath mailboxPath, MailboxSession session) {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);

        return mapper.findMailboxByPath(mailboxPath)
            .map(Throwing.<Mailbox, MessageManager>function(mailboxRow -> getMailbox(mailboxRow, session)).sneakyThrow())
            .switchIfEmpty(Mono.fromCallable(() -> {
                LOGGER.debug("Mailbox '{}' not found.", mailboxPath);
                throw new MailboxNotFoundException(mailboxPath);
            }));
    }

    @Override
    public MessageManager getMailbox(Mailbox mailboxRow, MailboxSession session) throws MailboxException {
        MailboxPath mailboxPath = mailboxRow.generateAssociatedPath();
        if (!assertUserHasAccessTo(mailboxRow, session)) {
            LOGGER.info("Mailbox '{}' does not belong to user '{}' but to '{}'", mailboxPath, session.getUser(), mailboxRow.getUser());
            throw new MailboxNotFoundException(mailboxPath);
        }

        LOGGER.debug("Loaded mailbox {}", mailboxPath);

        return createMessageManager(mailboxRow, session);
    }

    @Override
    public MessageManager getMailbox(MailboxId mailboxId, MailboxSession session) throws MailboxException {
        return block(getMailboxReactive(mailboxId, session));
    }

    @Override
    public Publisher<MessageManager> getMailboxReactive(MailboxId mailboxId, MailboxSession session) {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);

        return mapper.findMailboxById(mailboxId)
            .map(Throwing.<Mailbox, MessageManager>function(mailboxRow -> {
                if (!assertUserHasAccessTo(mailboxRow, session)) {
                    LOGGER.info("Mailbox '{} {}' does not belong to user '{}' but to '{}'", mailboxRow.getMailboxId().serialize(), mailboxRow.generateAssociatedPath(), session.getUser(), mailboxRow.getUser());
                    throw new MailboxNotFoundException(mailboxId);
                }

                LOGGER.debug("Loaded mailbox {} {}", mailboxRow.getMailboxId().serialize(), mailboxRow.generateAssociatedPath());

                return createMessageManager(mailboxRow, session);
            }).sneakyThrow());
    }

    private boolean assertUserHasAccessTo(Mailbox mailbox, MailboxSession session) {
        return belongsToCurrentUser(mailbox, session) || userHasLookupRightsOn(mailbox, session);
    }

    private boolean belongsToCurrentUser(Mailbox mailbox, MailboxSession session) {
        return mailbox.generateAssociatedPath().belongsTo(session);
    }

    private boolean userHasLookupRightsOn(Mailbox mailbox, MailboxSession session) {
        return storeRightManager.hasRight(mailbox, Right.Lookup, session);
    }

    @Override
    public Optional<MailboxId> createMailbox(MailboxPath mailboxPath, CreateOption createOption, MailboxSession mailboxSession) throws MailboxException {
        return MailboxReactorUtils.blockOptional(createMailboxReactive(mailboxPath, createOption, mailboxSession));
    }

    @Override
    public Mono<MailboxId> createMailboxReactive(MailboxPath mailboxPath, CreateOption createOption, MailboxSession mailboxSession) {
        LOGGER.debug("createMailbox {}", mailboxPath);

        return assertCanCreateReactive(mailboxSession, mailboxPath)
            .then(doCreateMailboxReactive(mailboxPath, createOption, mailboxSession));
    }

    private Mono<Void> assertCanAddMailbox(MailboxSession session, MailboxPath path) {
        if (path.isInbox()) {
            // An account can not do without its INBOX
            return Mono.empty();
        }
        return assertCanAddMailboxes(session, path, path.getHierarchyLevels(session.getPathDelimiter()).size(),
            missingParents(path, session, CreateParents.YES).map(missingParents -> missingParents.size() + 1));
    }

    /**
     * @param path one of the mailboxes to add
     * @param atMost how many mailboxes may be added, eg along with missing parents
     * @param exactly how many mailboxes are added: only computed close to the limit
     */
    private Mono<Void> assertCanAddMailboxes(MailboxSession session, MailboxPath path, int atMost, Mono<Integer> exactly) {
        boolean byJamesOrAnAdministrator = session.getLoggedInUser().isEmpty();
        if (byJamesOrAnAdministrator || mailboxCountLimit.isUnlimited() || atMost == 0) {
            return Mono.empty();
        }
        // Counted each time: what a node would remember does not hold for the others
        return mailboxSessionMapperFactory.getMailboxMapper(session)
            .countMailboxes(path.getNamespace(), path.getUser())
            .map(count -> mailboxCountLimit.maxMailboxes() - count)
            .filter(remaining -> atMost > remaining)
            .flatMap(remaining -> exactly.filter(added -> added > remaining))
            .flatMap(added -> Mono.error(new TooManyMailboxesException(mailboxCountLimit.maxMailboxes())));
    }

    private Mono<Void> createSubscriptionIfNeeded(MailboxPath mailboxPath, CreateOption createOption, MailboxSession session) {
        if (createOption.equals(CreateOption.CREATE_SUBSCRIPTION)) {
            SubscriptionMapper subscriptionMapper = mailboxSessionMapperFactory.getSubscriptionMapper(session);
            Subscription subscription = new Subscription(session.getUser(), mailboxPath.asEscapedString());
            // A stored subscription would hide a mailbox the user is subscribed to by default
            if (storeRightManager.isSubscribedByDefault(mailboxPath, session)) {
                return subscriptionMapper.deleteReactive(subscription);
            }
            return subscriptionMapper.saveReactive(subscription);
        }
        return Mono.empty();
    }

    private Mono<MailboxId> doCreateMailboxReactive(MailboxPath mailboxPath, CreateOption createOption, MailboxSession mailboxSession) {
        if (mailboxPath.getName().isEmpty()) {
            LOGGER.warn("Ignoring mailbox with empty name");
            return Mono.empty();
        } else {
            try {
                MailboxPath sanitizedMailboxPath = mailboxPath.sanitize(mailboxSession.getPathDelimiter());
                sanitizedMailboxPath.assertAcceptable(mailboxSession.getPathDelimiter());

                return mailboxExists(sanitizedMailboxPath, mailboxSession)
                    .flatMap(exists -> {
                        if (exists) {
                            return Mono.error(new MailboxExistsException(sanitizedMailboxPath.asString()));
                        } else {
                            return assertCanAddMailbox(mailboxSession, sanitizedMailboxPath)
                                .then(createMailboxesForPath(mailboxSession, createOption, sanitizedMailboxPath).takeLast(1).next());
                        }
                    })
                    .retryWhen(Retry.backoff(5, Duration.ofMillis(100))
                        .modifyErrorFilter(old -> old.and(e -> !(e instanceof MailboxException)))
                        .jitter(0.5)
                        .maxBackoff(Duration.ofSeconds(1)))
                    .flatMap(mailboxId -> ReactorUtils.logAsMono(() -> AuditTrail.entry()
                        .username(() -> sanitizedMailboxPath.getUser().asString())
                        .sessionId(() -> String.valueOf(mailboxSession.getSessionId().getValue()))
                        .protocol("mailbox")
                        .action("create")
                        .parameters(Throwing.supplier(() -> ImmutableMap.of("mailboxId", mailboxId.serialize(),
                            "mailboxPath", sanitizedMailboxPath.asString())))
                        .log("Mailbox Create")).thenReturn(mailboxId));
            } catch (MailboxNameException e) {
                return Mono.error(e);
            }
        }
    }

    private Flux<MailboxId> createMailboxesForPath(MailboxSession mailboxSession, CreateOption createOption, MailboxPath sanitizedMailboxPath) {
        // Create parents first
        // If any creation fails then the mailbox will not be created
        // TODO: transaction
        List<MailboxPath> intermediatePaths = sanitizedMailboxPath.getHierarchyLevels(mailboxSession.getPathDelimiter());
        boolean isRootPath = intermediatePaths.size() == 1;

        return Flux.fromIterable(intermediatePaths)
            .concatMap(path -> manageMailboxCreation(mailboxSession, isRootPath, path, createOption));
    }

    private Mono<MailboxId> manageMailboxCreation(MailboxSession mailboxSession, boolean isRootPath, MailboxPath mailboxPath, CreateOption createOption)  {
        if (mailboxPath.isInbox()) {
            return Mono.from(hasInbox(mailboxSession))
                .flatMap(hasInbox -> {
                    if (hasInbox) {
                        return duplicatedINBOXCreation(isRootPath, mailboxPath);
                    }
                    return performConcurrentMailboxCreation(mailboxSession, MailboxPath.inbox(mailboxSession), createOption);
                });
        }

        return performConcurrentMailboxCreation(mailboxSession, mailboxPath, createOption);
    }


    private Mono<MailboxId> duplicatedINBOXCreation(boolean isRootPath, MailboxPath mailbox) {
        if (isRootPath) {
            return Mono.error(new InboxAlreadyCreated(mailbox.getName()));
        }

        return Mono.empty();
    }

    private Mono<MailboxId> performConcurrentMailboxCreation(MailboxSession mailboxSession, MailboxPath mailboxPath, CreateOption createOption) {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(mailboxSession);
        return Mono.from(locker.executeReactiveWithLockReactive(mailboxPath,
                mapper.executeReactive(Mono.from(mapper.create(mailboxPath, UidValidity.generate()))), MailboxPathLocker.LockType.Write))
            .flatMap(mailbox ->
                // notify listeners
                eventBus.dispatch(EventFactory.mailboxAdded()
                            .randomEventId()
                            .mailboxSession(mailboxSession)
                            .mailbox(mailbox)
                            .build(),
                        new MailboxIdRegistrationKey(mailbox.getMailboxId()))
                    .thenReturn(mailbox.getMailboxId()))
            .onErrorResume(MailboxExistsException.class, e -> {
                LOGGER.info("{} mailbox was created concurrently", mailboxPath.asString());
                return Mono.empty();
            })
            .flatMap(any -> createSubscriptionIfNeeded(mailboxPath, createOption, mailboxSession).thenReturn(any))
            .flatMap(any -> inheritRightsReactive(mailboxSession, mailboxPath).thenReturn(any));
    }

    private Mono<Boolean> canCreateReactive(MailboxSession session, MailboxPath path) {
        if (path.belongsTo(session)) {
            return Mono.just(true);
        }

        return nearestExistingParent(session, path)
            .filterWhen(parent -> hasRightReactive(parent, Right.CreateMailbox, session))
            .hasElement();
    }

    private Mono<Void> assertCanCreateReactive(MailboxSession session, MailboxPath path) {
        return canCreateReactive(session, path)
            .filter(canCreate -> canCreate)
            .switchIfEmpty(Mono.error(() -> new InsufficientRightsException("user '" + session.getUser().asString() + "' is not allowed to create the mailbox '" + path.asString() + "'")))
            .then();
    }

    private Mono<MailboxPath> nearestExistingParent(MailboxSession session, MailboxPath path) {
        return Flux.fromIterable(path.getParents(session.getPathDelimiter()).reversed())
            .filterWhen(parent -> mailboxExists(parent, session))
            .next();
    }

    /**
     * The child gets the entries of its parent as they are stored, including anyone, authenticated or cross-domain
     * entries written before these grants were restricted.
     */
    private Mono<Void> inheritRightsReactive(MailboxSession mailboxSession, MailboxPath path) {
        return nearestExistingParent(mailboxSession, path)
            .flatMap(parent -> Mono.from(listRightsReactive(parent, mailboxSession)))
            .map(this::filterLookupOnlyEntries)
            .flatMap(acl -> {
                if (acl.getEntries().isEmpty()) {
                    return Mono.empty();
                }
                return storeRightManager.setRightsReactiveWithoutAccessControl(path, acl, mailboxSession);
            });
    }

    // A right to look up the parent can come from another child. A negative entry is always set on purpose: the child keeps it.
    private MailboxACL filterLookupOnlyEntries(MailboxACL acl) {
        return new MailboxACL(acl.getEntries().entrySet().stream()
            .filter(entry -> entry.getKey().isNegative() || !isLookupOnly(entry.getValue()))
            .collect(ImmutableMap.toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    private boolean isLookupOnly(Rfc4314Rights rights) {
        return rights.equals(new Rfc4314Rights(Right.Lookup));
    }

    @Override
    public void deleteMailbox(final MailboxPath mailboxPath, final MailboxSession session) throws MailboxException {
        LOGGER.info("deleteMailbox {}", mailboxPath);
        MailboxMapper mailboxMapper = mailboxSessionMapperFactory.getMailboxMapper(session);

        mailboxMapper.execute(() -> block(mailboxMapper.findMailboxByPath(mailboxPath)
            .flatMap(mailbox -> assertCanDeleteReactive(session, mailbox))
            .flatMap(mailbox -> doDeleteMailbox(mailboxMapper, mailbox, session))
            .switchIfEmpty(Mono.error(() -> new MailboxNotFoundException(mailboxPath)))));
    }

    @Override
    public Mailbox deleteMailbox(MailboxId mailboxId, MailboxSession session) throws MailboxException {
        LOGGER.info("deleteMailbox {}", mailboxId);
        MailboxMapper mailboxMapper = mailboxSessionMapperFactory.getMailboxMapper(session);

        return mailboxMapper.execute(() -> block(mailboxMapper.findMailboxById(mailboxId)
            .flatMap(mailbox -> assertCanDeleteReactive(session, mailbox))
            .flatMap(mailbox -> doDeleteMailbox(mailboxMapper, mailbox, session))));
    }

    @Override
    public Mono<Mailbox> deleteMailboxReactive(MailboxId mailboxId, MailboxSession session) {
        LOGGER.info("deleteMailbox {}", mailboxId);
        MailboxMapper mailboxMapper = mailboxSessionMapperFactory.getMailboxMapper(session);

        return mailboxMapper.executeReactive(mailboxMapper.findMailboxById(mailboxId)
            .flatMap(mailbox -> assertCanDeleteReactive(session, mailbox))
            .flatMap(mailbox -> doDeleteMailbox(mailboxMapper, mailbox, session)));
    }

    @Override
    public Mono<Void> deleteMailboxReactive(MailboxPath mailboxPath, MailboxSession session) {
        LOGGER.info("deleteMailbox {}", mailboxPath);
        MailboxMapper mailboxMapper = mailboxSessionMapperFactory.getMailboxMapper(session);

        return mailboxMapper.executeReactive(mailboxMapper.findMailboxByPath(mailboxPath)
            .flatMap(mailbox -> assertCanDeleteReactive(session, mailbox))
            .flatMap(mailbox -> doDeleteMailbox(mailboxMapper, mailbox, session))
            .switchIfEmpty(Mono.error(() -> new MailboxNotFoundException(mailboxPath))))
            .then();
    }

    private Mono<Mailbox> assertCanDeleteReactive(MailboxSession session, Mailbox mailbox) {
        MailboxPath path = mailbox.generateAssociatedPath();
        if (path.belongsTo(session)) {
            return Mono.just(mailbox);
        }
        return Mono.from(myRightsReactive(path, session))
            .flatMap(rights -> {
                if (rights.contains(Right.DeleteMailbox)) {
                    return Mono.just(mailbox);
                } else if (!rights.contains(Right.Lookup)) {
                    return Mono.error(new MailboxNotFoundException(path));
                }
                return Mono.error(new InsufficientRightsException("user '" + session.getUser().asString() + "' is not allowed to delete the mailbox '" + path.asString() + "'"));
            });
    }

    private Mono<MailboxPath> assertCanDeleteWhenRename(MailboxSession session, MailboxPath path) {
        if (path.belongsTo(session)) {
            return Mono.just(path);
        }
        return Mono.from(myRightsReactive(path, session))
            .flatMap(rights -> {
                if (rights.contains(Right.DeleteMailbox)) {
                    return Mono.just(path);
                } else if (!rights.contains(Right.Lookup)) {
                    return Mono.error(new MailboxNotFoundException(path));
                } else {
                    return Mono.error(new InsufficientRightsException("user '" + session.getUser().asString() + "' is not allowed to delete the mailbox '" + path.asString() + "'"));
                }
            });
    }

    private Mono<Mailbox> doDeleteMailbox(MailboxMapper mailboxMapper, Mailbox mailbox, MailboxSession session) {
        MessageMapper messageMapper = mailboxSessionMapperFactory.getMessageMapper(session);

        Mono<QuotaRoot> quotaRootPublisher = Mono.fromCallable(() -> quotaRootResolver.getQuotaRoot(mailbox.generateAssociatedPath()));
        Mono<Long> messageCountPublisher = Mono.from(messageMapper.getMailboxCountersReactive(mailbox))
            .map(MailboxCounters::getCount);

        return quotaRootPublisher.zipWith(messageCountPublisher).flatMap(quotaRootWithMessageCount -> messageMapper.findInMailboxReactive(mailbox, MessageRange.all(), MessageMapper.FetchType.METADATA, UNLIMITED)
            .map(message -> MetadataWithMailboxId.from(message.metaData(), message.getMailboxId()))
            .collect(ImmutableList.toImmutableList())
            .flatMap(metadata -> {
                long totalSize = metadata.stream()
                    .mapToLong(MetadataWithMailboxId::getSize)
                    .sum();

                return preDeletionHooks.runHooks(PreDeletionHook.DeleteOperation.from(metadata))
                    .then(mailboxMapper.delete(mailbox))
                    .then(eventBus.dispatch(EventFactory.mailboxDeleted()
                            .randomEventId()
                            .mailboxSession(session)
                            .mailbox(mailbox)
                            .quotaRoot(quotaRootWithMessageCount.getT1())
                            .mailboxACL(mailbox.getACL())
                            .quotaCount(QuotaCountUsage.count(quotaRootWithMessageCount.getT2()))
                            .quotaSize(QuotaSizeUsage.size(totalSize))
                            .build(),
                        new MailboxIdRegistrationKey(mailbox.getMailboxId())));
            })
            .retryWhen(RETRY_BACKOFF_SPEC)
            // We need to create a copy of the mailbox as maybe we can not refer to the real
            // mailbox once we remove it
            .thenReturn(new Mailbox(mailbox)));
    }

    @Override
    public List<MailboxRenamedResult> renameMailbox(MailboxPath from, MailboxPath to, RenameOption option,
                                                    MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(renameMailboxReactive(from, to, option, session));
    }

    @Override
    public Mono<List<MailboxRenamedResult>> renameMailboxReactive(MailboxPath from, MailboxPath to, RenameOption option, MailboxSession session) {
        return renameMailboxReactive(from, to, option, session, session, CreateParents.YES);
    }

    /**
     * Renames a mailbox across two sessions, typically to move it into another account.
     *
     * Unlike the single session variant, it does not create the missing parents of the destination: the caller
     * migrates a whole hierarchy and handles each of its levels itself.
     */
    public Mono<List<MailboxRenamedResult>> renameMailboxReactive(MailboxPath from, MailboxPath to, RenameOption option,
                                                                  MailboxSession fromSession, MailboxSession toSession) {
        return renameMailboxReactive(from, to, option, fromSession, toSession, CreateParents.NO);
    }

    private Mono<List<MailboxRenamedResult>> renameMailboxReactive(MailboxPath from, MailboxPath to, RenameOption option,
                                                                   MailboxSession fromSession, MailboxSession toSession, CreateParents createParents) {
        LOGGER.debug("renameMailbox {} to {}", from, to);
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(fromSession);
        Mono<List<Mailbox>> mailboxesToBeRenamed = retrieveSubMailboxes(from, to, fromSession, mapper);

        return sanitizedMailboxPath(to, toSession)
            .flatMap(sanitizedPath -> processRename(mailboxesToBeRenamed, sanitizedPath, option, fromSession, toSession, createParents));
    }

    private Mono<List<Mailbox>> retrieveSubMailboxes(MailboxPath from, MailboxPath to, MailboxSession fromSession, MailboxMapper mapper) {
        // Renaming INBOX leaves its sub-mailboxes in place (RFC 9051 section 6.3.6): it can be renamed under itself
        if (!to.equals(from) && !from.isInbox() && to.getHierarchyLevels(fromSession.getPathDelimiter()).contains(from)) {
            return Mono.error(new MailboxNameException("Can not rename " + from.asString() + " into its own sub-tree: " + to.asString()));
        }
        if (from.getUser() == null) {
            // eg the bare user namespace "#user" given by IMAP: designates no mailbox
            return Mono.error(new MailboxNotFoundException(from));
        }

        return assertCanDeleteWhenRename(fromSession, from)
            .then(Mono.defer(() -> getMailboxWithPathLikeUponRename(mapper, MailboxQuery.builder()
                    .userAndNamespaceFrom(from)
                    .expression(new PrefixedWildcard(from.getName()))
                    .build()
                    .asUserBound())
                .filter(mailbox -> mailbox.generateAssociatedPath().getHierarchyLevels(fromSession.getPathDelimiter()).contains(from))
                .sort(Comparator.comparing(mailbox -> mailbox.generateAssociatedPath().getHierarchyLevels(fromSession.getPathDelimiter()).size()))
                .collectList()
                .<List<Mailbox>>handle((mailboxes, sink) -> {
                    if (mailboxes.stream().map(mailbox -> mailbox.generateAssociatedPath()).anyMatch(from::equals)) {
                        sink.next(mailboxes);
                    } else {
                        sink.error(new MailboxNotFoundException(from));
                    }
                })))
            .flatMap(mailboxes -> assertCanDeleteSubMailboxesWhenRename(fromSession, from, to, mailboxes));
    }

    private Mono<List<Mailbox>> assertCanDeleteSubMailboxesWhenRename(MailboxSession session, MailboxPath from, MailboxPath to, List<Mailbox> mailboxes) {
        if (from.belongsTo(session) || from.getUser().equals(to.getUser())) {
            return Mono.just(mailboxes);
        }
        // Moving another user's mailboxes out of their owner's namespace would make the caller owner of them,
        // and the owner has every right. The DeleteMailbox right (RFC 4314) allows renaming, not taking ownership.
        return Mono.error(new InsufficientRightsException("user '" + session.getUser().asString()
            + "' is not allowed to move '" + from.asString() + "' out of its owner's namespace"));
    }

    protected Flux<Mailbox> getMailboxWithPathLikeUponRename(MailboxMapper mapper, MailboxQuery.UserBound query) {
        return mapper.findMailboxWithPathLike(query);
    }

    private Mono<List<MailboxRenamedResult>> renameSubscriptionsIfNeeded(List<MailboxRenamedResult> renamedResults,
                                                                         RenameOption option, MailboxSession fromSession, MailboxSession toSession) {
        if (option == RenameOption.RENAME_SUBSCRIPTIONS) {
            SubscriptionMapper subscriptionMapper = mailboxSessionMapperFactory.getSubscriptionMapper(fromSession);

            return subscriptionMapper.findSubscriptionsForUserReactive(fromSession.getUser())
                .map(Subscription::getMailbox)
                .collect(ImmutableSet.toImmutableSet())
                .flatMap(subscribedMailboxes -> Flux.fromIterable(renamedResults)
                    .concatMap(renamedResult -> {
                        Subscription renamedSubscription = new Subscription(toSession.getUser(), renamedResult.getDestinationPath().asEscapedString());
                        Function<Subscription, Mono<Void>> renameFunction = subscription -> subscriptionMapper.deleteReactive(subscription)
                            .then(storedSubscriptionKeepsItsMeaning(renamedResult, fromSession, toSession)
                                ? subscriptionMapper.saveReactive(renamedSubscription)
                                : subscriptionMapper.deleteReactive(renamedSubscription));
                        Subscription legacySubscription = new Subscription(fromSession.getUser(), renamedResult.getOriginPath().getName());
                        if (subscribedMailboxes.contains(legacySubscription.getMailbox())) {
                            return renameFunction.apply(legacySubscription);
                        }
                        Subscription subscription = new Subscription(fromSession.getUser(), renamedResult.getOriginPath().asEscapedString());
                        if (subscribedMailboxes.contains(subscription.getMailbox())) {
                            return renameFunction.apply(subscription);
                        }
                        return Mono.empty();
                    })
                    .then()
                    .thenReturn(renamedResults));
        }
        return Mono.just(renamedResults);
    }

    // Where the user is subscribed by default, a stored subscription means that they hid the mailbox. Moved between such a
    // path and an ordinary one, it would hide a mailbox the user is subscribed to, or subscribe them to one they hid.
    private boolean storedSubscriptionKeepsItsMeaning(MailboxRenamedResult renamedResult, MailboxSession fromSession, MailboxSession toSession) {
        return storeRightManager.isSubscribedByDefault(renamedResult.getOriginPath(), fromSession)
            == storeRightManager.isSubscribedByDefault(renamedResult.getDestinationPath(), toSession);
    }

    @Override
    public List<MailboxRenamedResult> renameMailbox(MailboxId mailboxId, MailboxPath newMailboxPath, RenameOption option,
                                                    MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(renameMailboxReactive(mailboxId, newMailboxPath, option, session));
    }

    @Override
    public Mono<List<MailboxRenamedResult>> renameMailboxReactive(MailboxId mailboxId, MailboxPath newMailboxPath, RenameOption option,
                                                                  MailboxSession session) {
        LOGGER.debug("renameMailbox {} to {}", mailboxId, newMailboxPath);
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);

        Mono<List<Mailbox>> fromMailboxPublisher = mapper.findMailboxById(mailboxId)
            .flatMap(from -> retrieveSubMailboxes(from.generateAssociatedPath(), newMailboxPath, session, mapper))
            .switchIfEmpty(Mono.error(() -> new MailboxNotFoundException(mailboxId)));

        return sanitizedMailboxPath(newMailboxPath, session)
            .flatMap(sanitizedPath -> processRename(fromMailboxPublisher, sanitizedPath, option, session, session, CreateParents.YES));
    }

    private Mono<MailboxPath> sanitizedMailboxPath(MailboxPath mailboxPath, MailboxSession session) {
        Function<MailboxPath, Mono<Boolean>> assertNewMailboxPathDoesNotExist = newMailboxPath -> mailboxExists(mailboxPath, session)
            .map(FunctionalUtils.negate());

        Function<MailboxPath, Mono<Boolean>> assertRightToCreate = newMailboxPath -> canCreateReactive(session, mailboxPath);

        // Check the right to create first, not to tell whether a mailbox the user cannot create exists
        return Mono.fromCallable(() -> mailboxPath.sanitize(session.getPathDelimiter()))
            .filterWhen(assertRightToCreate)
            .switchIfEmpty(Mono.error(() -> new InsufficientRightsException("user '" + session.getUser().asString() + "' is not allowed to create the mailbox '" + mailboxPath.asString() + "'")))
            .filterWhen(assertNewMailboxPathDoesNotExist)
            .switchIfEmpty(Mono.error(() -> new MailboxExistsException(mailboxPath.toString())))
            .flatMap(newMailboxPath -> Mono.fromCallable(() -> newMailboxPath.assertAcceptable(session.getPathDelimiter())));
    }

    private Mono<List<MailboxRenamedResult>> processRename(Mono<List<Mailbox>> fromMailboxPublisher, MailboxPath to, RenameOption option,
                                                           MailboxSession fromSession, MailboxSession toSession, CreateParents createParents) {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(fromSession);

        // The source and the destination are validated (existence, rights, sub-tree) before any parent is created,
        // so that a refused RENAME creates nothing. Parents are created outside the rename transaction, as CREATE does.
        return fromMailboxPublisher
            .doOnNext(Throwing.<List<Mailbox>>consumer(mailboxes -> assertRenamedNamesLength(mailboxes, to)).sneakyThrow())
            .flatMap(mailboxes -> {
                AtomicReference<QuotaUsageMove> usageMove = new AtomicReference<>(QuotaUsageMove.NONE);
                return missingParents(to, toSession, createParents)
                    .flatMap(missingParents -> assertCanAddMailboxesUponRename(mailboxes, to, missingParents, toSession)
                        .then(createParents(missingParents, toSession)))
                    .flatMap(createdParents -> mapper.executeReactive(renameSubMailboxes(to, mapper, mailboxes.get(0).generateAssociatedPath(), mailboxes, fromSession, toSession, usageMove))
                        // A rename refused by the destination quota creates nothing
                        .onErrorResume(OverQuotaException.class, e -> deleteCreatedParents(createdParents).then(Mono.error(e))))
                    // The usage moves as soon as the mailboxes are renamed, whatever happens to the events and subscriptions.
                    // Failing to move it must not prevent the events and subscriptions of the renamed mailboxes either.
                    .flatMap(renamedResults -> moveQuotaUsage(usageMove.get())
                        .onErrorResume(e -> ReactorUtils.logAsMono(() -> LOGGER.error("Could not move the quota usage {} of renamed mailboxes", usageMove.get(), e)))
                        .thenReturn(renamedResults))
                    .flatMap(renamedResults -> dispatchRenamedEvents(renamedResults, fromSession)
                        .doOnNext(result -> AuditTrail.entry()
                            .username(() -> fromSession.getUser().asString())
                            .sessionId(() -> String.valueOf(fromSession.getSessionId().getValue()))
                            .protocol("mailbox")
                            .action("rename")
                            .parameters(Throwing.supplier(() -> ImmutableMap.of("mailboxId", result.getMailboxId().serialize(),
                                "fromMailboxPath", result.getOriginPath().asString(),
                                "toMailboxPath", result.getDestinationPath().asString())))
                            .log("Mailbox Rename"))
                        .collectList())
                    .flatMap(renamedResults -> renameSubscriptionsIfNeeded(renamedResults, option, fromSession, toSession))
                    .flatMap(renamedResults -> keepReadOnlyAnnotationsOnInbox(renamedResults, fromSession, toSession).thenReturn(renamedResults));
            });
    }

    /**
     * The sub-mailboxes get a longer name when their parent does: checked before renaming anything, for all of them to be
     * renamed or none. A name over the limit already can still be shortened.
     */
    private void assertRenamedNamesLength(List<Mailbox> mailboxes, MailboxPath to) throws TooLongMailboxNameException {
        MailboxPath from = mailboxes.get(0).generateAssociatedPath();
        for (Mailbox mailbox : mailboxesToRename(from, mailboxes)) {
            String newName = renamed(mailbox.getName(), from, to);
            if (newName.length() > MAX_MAILBOX_NAME_LENGTH && newName.length() > mailbox.getName().length()) {
                throw new TooLongMailboxNameException("Renaming '" + from.getName() + "' gives a sub-mailbox a name exceeding the maximum allowed length of "
                    + MAX_MAILBOX_NAME_LENGTH + " characters");
            }
        }
    }

    // Renaming INBOX renames the INBOX mailbox itself but leaves its sub-mailboxes in place.
    // The list is sorted shallowest-first, so the first entry is the renamed root.
    private static List<Mailbox> mailboxesToRename(MailboxPath from, List<Mailbox> mailboxes) {
        return from.isInbox() ? mailboxes.subList(0, 1) : mailboxes;
    }

    private static String renamed(String name, MailboxPath from, MailboxPath to) {
        return to.getName() + name.substring(from.getName().length());
    }

    private Mono<Void> deleteCreatedParents(List<MailboxPath> createdParents) {
        return Flux.fromIterable(Lists.reverse(createdParents))
            .concatMap(parent -> deleteMailboxReactive(parent, createSystemSession(parent.getUser()))
                .onErrorResume(e -> ReactorUtils.logAsMono(() -> LOGGER.warn("Failed to delete {} created for a refused rename", parent, e))))
            .then();
    }

    private record QuotaUsageMove(QuotaRoot from, QuotaRoot to, QuotaCountUsage count, QuotaSizeUsage size) {
        static final QuotaUsageMove NONE = new QuotaUsageMove(null, null, QuotaCountUsage.count(0), QuotaSizeUsage.size(0));

        boolean isEmpty() {
            return count.asLong() == 0 && size.asLong() == 0;
        }
    }

    /**
     * Renaming mailboxes into another quota root (eg under a mailbox of another user) moves their messages: the
     * destination quota is checked before, and the usage is moved along after.
     */
    private Mono<QuotaUsageMove> quotaUsageToMove(List<Mailbox> mailboxes, MailboxPath to, MailboxSession fromSession, MailboxSession toSession) {
        MailboxPath from = mailboxes.get(0).generateAssociatedPath();
        List<Mailbox> movedMailboxes = mailboxesToRename(from, mailboxes);
        MessageMapper messageMapper = mailboxSessionMapperFactory.getMessageMapper(fromSession);

        return Mono.zip(Mono.from(quotaRootResolver.getQuotaRootReactive(from)), Mono.from(quotaRootResolver.getQuotaRootReactive(to)))
            .filter(roots -> !roots.getT1().equals(roots.getT2()))
            .flatMap(roots -> Flux.fromIterable(movedMailboxes)
                .concatMap(mailbox -> messageMapper.findInMailboxReactive(mailbox, MessageRange.all(), MessageMapper.FetchType.METADATA, UNLIMITED))
                .map(MailboxMessage::getFullContentOctets)
                .reduce(new long[] {0, 0}, (countAndSize, messageSize) -> new long[] {countAndSize[0] + 1, countAndSize[1] + messageSize})
                .map(countAndSize -> new QuotaUsageMove(roots.getT1(), roots.getT2(),
                    QuotaCountUsage.count(countAndSize[0]), QuotaSizeUsage.size(countAndSize[1]))))
            .filter(usageMove -> !usageMove.isEmpty())
            .flatMap(usageMove -> checkQuotaUponRename(usageMove, fromSession, toSession).thenReturn(usageMove))
            .defaultIfEmpty(QuotaUsageMove.NONE);
    }

    private Mono<Void> checkQuotaUponRename(QuotaUsageMove usageMove, MailboxSession fromSession, MailboxSession toSession) {
        if (fromSession != toSession) {
            // Moving the mailboxes of an account to another one (username change): an administrative operation
            return Mono.empty();
        }
        return Mono.from(quotaManager.getQuotasReactive(usageMove.to()))
            .doOnNext(Throwing.<QuotaManager.Quotas>consumer(quotas -> new QuotaChecker(quotas, usageMove.to())
                .tryAddition(usageMove.count().asLong(), usageMove.size().asLong())).sneakyThrow())
            .then();
    }

    private Mono<Void> moveQuotaUsage(QuotaUsageMove usageMove) {
        if (usageMove.isEmpty()) {
            return Mono.empty();
        }
        return Mono.justOrEmpty(quotaComponents.getCurrentQuotaManager())
            .flatMap(currentQuotaManager -> Mono.from(currentQuotaManager.decrease(new QuotaOperation(usageMove.from(), usageMove.count(), usageMove.size())))
                .then(Mono.from(currentQuotaManager.increase(new QuotaOperation(usageMove.to(), usageMove.count(), usageMove.size())))));
    }

    /**
     * The server manages read-only annotations of INBOX, such as delegation restrictions: renaming INBOX must not
     * get rid of them. They move to a new INBOX, which RFC 9051 section 6.3.6 has the server create anyway.
     *
     * Only an INBOX moved into the account of another user across two sessions (username change) becomes the INBOX
     * of that user: its annotations go along. A user renaming their INBOX into a mailbox shared by another user,
     * which a delegatee acting as the owner can do, must not carry the restrictions of the delegator away.
     */
    private Mono<Void> keepReadOnlyAnnotationsOnInbox(List<MailboxRenamedResult> renamedResults, MailboxSession fromSession, MailboxSession toSession) {
        return Flux.fromIterable(renamedResults)
            .filter(result -> result.getOriginPath().isInbox())
            .filter(result -> fromSession == toSession
                || result.getOriginPath().getUser().equals(result.getDestinationPath().getUser()))
            .concatMap(result -> {
                MailboxPath inbox = result.getOriginPath();
                MailboxSession ownerSession = createSystemSession(inbox.getUser());
                Mono<MailboxId> newInbox = Mono.from(createMailboxReactive(inbox, ownerSession))
                    .onErrorResume(MailboxExistsException.class, e -> getMailboxReactive(inbox, ownerSession).map(MessageManager::getId));
                return Mono.from(annotationManager.moveReadOnlyAnnotations(result.getMailboxId(), newInbox, ownerSession));
            })
            .then();
    }

    private Mono<List<MailboxPath>> missingParents(MailboxPath to, MailboxSession session, CreateParents createParents) {
        if (createParents == CreateParents.NO) {
            return Mono.just(ImmutableList.of());
        }
        return Flux.fromIterable(to.getParents(session.getPathDelimiter()))
            .filterWhen(parent -> mailboxExists(parent, session).map(FunctionalUtils.negate()))
            .collectList();
    }

    /**
     * RFC 3501 section 6.3.5 / RFC 9051 section 6.3.6: the server SHOULD create any superior hierarchical
     * names that are needed for the RENAME command to complete successfully.
     *
     * The right to create the destination was checked against its nearest existing parent, as CREATE does.
     */
    private Mono<List<MailboxPath>> createParents(List<MailboxPath> missingParents, MailboxSession session) {
        boolean isRootPath = false;
        return Flux.fromIterable(missingParents)
            .concatMap(parent -> manageMailboxCreation(session, isRootPath, parent, CreateOption.NONE).thenReturn(parent))
            .collectList();
    }

    private Mono<Void> assertCanAddMailboxesUponRename(List<Mailbox> mailboxes, MailboxPath to, List<MailboxPath> missingParents, MailboxSession session) {
        MailboxPath from = mailboxes.get(0).generateAssociatedPath();
        int added = missingParents.size() + mailboxesAddedToTheDestinationAccount(from, to, mailboxes);
        return assertCanAddMailboxes(session, to, added, Mono.just(added));
    }

    private static int mailboxesAddedToTheDestinationAccount(MailboxPath from, MailboxPath to, List<Mailbox> mailboxes) {
        boolean sameAccount = from.getUser().equals(to.getUser()) && from.getNamespace().equals(to.getNamespace());
        if (sameAccount && !from.isInbox()) {
            return 0;
        }
        // A renamed INBOX is created again
        return mailboxesToRename(from, mailboxes).size();
    }

    private Flux<MailboxRenamedResult> dispatchRenamedEvents(List<MailboxRenamedResult> renamedResults, MailboxSession fromSession) {
        return Flux.fromIterable(renamedResults)
                .concatMap(result -> eventBus.dispatch(EventFactory.mailboxRenamed()
                        .randomEventId()
                        .mailboxSession(fromSession)
                        .mailboxId(result.getMailboxId())
                        .oldPath(result.getOriginPath())
                        .newPath(result.getDestinationPath())
                        .build(),
                    new MailboxIdRegistrationKey(result.getMailboxId()))
                    .thenReturn(result));
    }

    private Mono<List<MailboxRenamedResult>> renameSubMailboxes(MailboxPath newMailboxPath, MailboxMapper mapper,
                                               MailboxPath from, List<Mailbox> mailboxes, MailboxSession fromSession, MailboxSession toSession,
                                                                AtomicReference<QuotaUsageMove> usageMove) {
        List<Mailbox> mailboxesToRename = mailboxesToRename(from, mailboxes);
        // The usage to move to another quota root is counted, and the destination quota checked, right before renaming,
        // under the rename lock. This lock only covers the renamed root path (and does nothing on some backends): messages
        // concurrently added or expunged may still make the usage drift.
        return Mono.from(locker.executeReactiveWithLockReactive(from, quotaUsageToMove(mailboxes, newMailboxPath, fromSession, toSession)
            .doOnNext(usageMove::set)
            .then(renameEach(newMailboxPath, mapper, from, mailboxesToRename)), MailboxPathLocker.LockType.Write));
    }

    private Mono<List<MailboxRenamedResult>> renameEach(MailboxPath newMailboxPath, MailboxMapper mapper,
                                                        MailboxPath from, List<Mailbox> mailboxesToRename) {
        return Flux.fromIterable(mailboxesToRename)
            .concatMap(sub -> {
                String subOriginalName = sub.getName();
                String subNewName = renamed(subOriginalName, from, newMailboxPath);
                MailboxPath fromPath = new MailboxPath(from, subOriginalName);
                sub.setNamespace(newMailboxPath.getNamespace());
                sub.setName(subNewName);
                sub.setUser(newMailboxPath.getUser());
                return mapper.rename(sub, fromPath)
                    .map(mailboxId -> new MailboxRenamedResult(sub.getMailboxId(), fromPath, sub.generateAssociatedPath()))
                    .retryWhen(Retry.backoff(5, Duration.ofMillis(10)))
                    .doOnSuccess(any -> LOGGER.debug("Rename mailbox sub-mailbox {} to {}", subOriginalName, subNewName));
            }, LOW_CONCURRENCY)
            .collectList();
    }

    @Override
    public List<MessageRange> copyMessages(MessageRange set, MailboxPath from, MailboxPath to, MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(copyMessagesReactive(set, from, to, session).collectList());
    }

    @Override
    public List<MessageRange> copyMessages(MessageRange set, MailboxId from, MailboxId to, MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(copyMessagesReactive(set, from, to, session).collectList());
    }

    @Override
    public Flux<MessageRange> copyMessagesReactive(MessageRange set, MailboxPath from, MailboxPath to, MailboxSession session) {
        return Mono.zip(Mono.from(getMailboxReactive(from, session)), Mono.from(getMailboxReactive(to, session)))
            .flatMapMany(fromTo -> {
                StoreMessageManager fromMessageManager = (StoreMessageManager) fromTo.getT1();
                StoreMessageManager toMessageManager = (StoreMessageManager) fromTo.getT2();

                return fromMessageManager.copyTo(set, toMessageManager, session);
            });
    }

    @Override
    public Flux<MessageRange> copyMessagesReactive(MessageRange set, MailboxId from, MailboxId to, MailboxSession session) {
        return Mono.zip(Mono.from(getMailboxReactive(from, session)), Mono.from(getMailboxReactive(to, session)))
            .flatMapMany(fromTo -> {
                StoreMessageManager fromMessageManager = (StoreMessageManager) fromTo.getT1();
                StoreMessageManager toMessageManager = (StoreMessageManager) fromTo.getT2();

                return fromMessageManager.copyTo(set, toMessageManager, session);
            });
    }

    @Override
    public List<MessageRange> moveMessages(MessageRange set, MailboxPath from, MailboxPath to, MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(moveMessagesReactive(set, from, to, session).collectList());
    }

    @Override
    public List<MessageRange> moveMessages(MessageRange set, MailboxId from, MailboxId to, MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(moveMessagesReactive(set, from, to, session).collectList());
    }

    @Override
    public Flux<MessageRange> moveMessagesReactive(MessageRange set, MailboxPath from, MailboxPath to, MailboxSession session) {
        return Mono.zip(Mono.from(getMailboxReactive(from, session)), Mono.from(getMailboxReactive(to, session)))
            .flatMapMany(fromTo -> {
                StoreMessageManager fromMessageManager = (StoreMessageManager) fromTo.getT1();
                StoreMessageManager toMessageManager = (StoreMessageManager) fromTo.getT2();

                return fromMessageManager.moveTo(set, toMessageManager, session);
            });
    }

    @Override
    public Flux<MessageRange> moveMessagesReactive(MessageRange set, MailboxId from, MailboxId to, MailboxSession session) {
        return Mono.zip(Mono.from(getMailboxReactive(from, session)), Mono.from(getMailboxReactive(to, session)))
            .flatMapMany(fromTo -> {
                StoreMessageManager fromMessageManager = (StoreMessageManager) fromTo.getT1();
                StoreMessageManager toMessageManager = (StoreMessageManager) fromTo.getT2();

                return fromMessageManager.moveTo(set, toMessageManager, session);
            });
    }

    @Override
    public Flux<MessageRange> moveMessagesReactive(List<MessageRange> sets, MailboxId from, MailboxId to, MailboxSession session) {
        return Mono.zip(Mono.from(getMailboxReactive(from, session)), Mono.from(getMailboxReactive(to, session)))
            .flatMapMany(fromTo -> {
                StoreMessageManager fromMessageManager = (StoreMessageManager) fromTo.getT1();
                StoreMessageManager toMessageManager = (StoreMessageManager) fromTo.getT2();

                return fromMessageManager.moveTo(sets, toMessageManager, session);
            });
    }

    @Override
    public Flux<MessageRange> copyMessagesReactive(List<MessageRange> sets, MailboxId from, MailboxId to, MailboxSession session) {
        return Mono.zip(Mono.from(getMailboxReactive(from, session)), Mono.from(getMailboxReactive(to, session)))
            .flatMapMany(fromTo -> {
                StoreMessageManager fromMessageManager = (StoreMessageManager) fromTo.getT1();
                StoreMessageManager toMessageManager = (StoreMessageManager) fromTo.getT2();

                return fromMessageManager.copyTo(sets, toMessageManager, session);
            });
    }

    @Override
    public Flux<MailboxMetaData> search(MailboxQuery expression, MailboxSearchFetchType fetchType, MailboxSession session) {
        Mono<List<Mailbox>> mailboxesMono = storeRightManager.findMailboxes(expression, Right.Lookup, session).collectList();

        return mailboxesMono
            .publishOn(Schedulers.parallel())
            .flatMapMany(mailboxes -> Flux.fromIterable(mailboxes)
                .filter(expression::matches)
                .transform(metadataTransformation(fetchType, session, mailboxes)))
            .sort(MailboxMetaData.COMPARATOR);
    }

    private Function<Flux<Mailbox>, Flux<MailboxMetaData>> metadataTransformation(MailboxSearchFetchType fetchType, MailboxSession session, List<Mailbox> mailboxes) {
        if (fetchType == MailboxSearchFetchType.Counters) {
            return withCounters(session, mailboxes);
        }
        return withoutCounters(session, mailboxes);
    }

    private Function<Flux<Mailbox>, Flux<MailboxMetaData>> withCounters(MailboxSession session, List<Mailbox> mailboxes) {
        MessageMapper messageMapper = mailboxSessionMapperFactory.getMessageMapper(session);
        Map<MailboxPath, Boolean> parentMap = parentMap(mailboxes, session);
        int concurrency = 4;
        return mailboxFlux -> mailboxFlux
            .flatMap(mailbox -> retrieveCounters(messageMapper, mailbox, session)
                .map(Throwing.<MailboxCounters, MailboxMetaData>function(
                    counters -> toMailboxMetadata(session, parentMap, mailbox, counters))
                    .sneakyThrow()),
                concurrency);
    }

    private Map<MailboxPath, Boolean> parentMap(List<Mailbox> mailboxes, MailboxSession session) {
        return mailboxes.stream()
            .flatMap(mailbox -> mailbox.generateAssociatedPath()
                .getParents(session.getPathDelimiter())
                .stream())
            .collect(ImmutableMap.toImmutableMap(
                Function.identity(),
                any -> true,
                (a, b) -> true));
    }

    private Function<Flux<Mailbox>, Flux<MailboxMetaData>> withoutCounters(MailboxSession session, List<Mailbox> mailboxes) {
        Map<MailboxPath, Boolean> parentMap = parentMap(mailboxes, session);
        return mailboxFlux -> mailboxFlux
                .map(Throwing.<Mailbox, MailboxMetaData>function(
                    mailbox -> toMailboxMetadata(session, parentMap, mailbox, MailboxCounters.empty(mailbox.getMailboxId())))
                    .sneakyThrow());
    }

    private Mono<MailboxCounters> retrieveCounters(MessageMapper messageMapper, Mailbox mailbox, MailboxSession session) {
        return messageMapper.getMailboxCountersReactive(mailbox)
            .filter(Throwing.<MailboxCounters>predicate(counter -> storeRightManager.hasRight(mailbox, Right.Read, session)).sneakyThrow())
            .switchIfEmpty(Mono.just(MailboxCounters.empty(mailbox.getMailboxId())));
    }

    private Flux<MailboxId> accessibleMailboxIds(MultimailboxesSearchQuery.Namespace namespace, Right right, MailboxSession session) {
        MailboxQuery.Builder queryBuilder = namespace.accessDelegatedMailboxes() ? MailboxQuery.builder() : MailboxQuery.privateMailboxesBuilder(session);
        MailboxQuery query = queryBuilder.matchesAllMailboxNames().build();
        return storeRightManager.findMailboxes(query, right, session)
            .filter(query::matches)
            .map(Mailbox::getMailboxId);
    }

    static MailboxQuery.UserBound toSingleUserQuery(MailboxQuery mailboxQuery, MailboxSession mailboxSession) {
        return MailboxQuery.builder()
            .namespace(mailboxQuery.getNamespace().orElse(MailboxConstants.USER_NAMESPACE))
            .username(mailboxQuery.getUser().orElse(mailboxSession.getUser()))
            .expression(mailboxQuery.getMailboxNameExpression()
                .includeChildren())
            .build()
            .asUserBound();
    }

    private MailboxMetaData toMailboxMetadata(MailboxSession session, Map<MailboxPath, Boolean> parentMap, Mailbox mailbox, MailboxCounters counters) throws UnsupportedRightException {
        return new MailboxMetaData(
            mailbox,
            session.getPathDelimiter(),
            computeChildren(parentMap, mailbox),
            Selectability.NONE,
            storeRightManager.getResolvedMailboxACL(mailbox, session),
            counters);
    }

    private MailboxMetaData.Children computeChildren(Map<MailboxPath, Boolean> parentMap, Mailbox mailbox) {
        if (parentMap.getOrDefault(mailbox.generateAssociatedPath(), false)) {
            return MailboxMetaData.Children.HAS_CHILDREN;
        } else {
            return MailboxMetaData.Children.HAS_NO_CHILDREN;
        }
    }

    @Override
    public Flux<MessageId> search(MultimailboxesSearchQuery expression, MailboxSession session, SearchOptions searchOptions) {
        return getInMailboxIds(expression, session)
            .filter(id -> !expression.getNotInMailboxes().contains(id))
            .collect(ImmutableSet.toImmutableSet())
            .flatMapMany(Throwing.function(ids -> index.search(session, ids, expression.getSearchQuery(), searchOptions)));
    }

    @Override
    public Flux<MessageId> getThread(ThreadId threadId, MailboxSession session) {
        return threadIdGuessingAlgorithm.getMessageIdsInThread(threadId, session);
    }

    public Flux<MailboxId> getInMailboxIds(MultimailboxesSearchQuery expression, MailboxSession session) {
        if (expression.getInMailboxes().isEmpty()) {
            return accessibleMailboxIds(expression.getNamespace(), Right.Read, session);
        } else {
            return filterReadable(expression.getInMailboxes(), session)
                .filter(mailbox -> expression.getNamespace().keepAccessible(mailbox))
                .map(Mailbox::getMailboxId);
        }
    }

    private Flux<Mailbox> filterReadable(ImmutableSet<MailboxId> inMailboxes, MailboxSession session) {
        MailboxMapper mailboxMapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        return Flux.fromIterable(inMailboxes)
            .concatMap(mailboxMapper::findMailboxById)
            .filter(Throwing.<Mailbox>predicate(mailbox -> storeRightManager.hasRight(mailbox, Right.Read, session)).sneakyThrow());
    }

    @Override
    public Mono<Boolean> mailboxExists(MailboxPath mailboxPath, MailboxSession session) {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);

        return mapper.pathExists(mailboxPath);
    }

    /**
     * End processing of Request for session
     */
    @Override
    public void endProcessingRequest(MailboxSession session) {
        mailboxSessionMapperFactory.endProcessingRequest(session);
    }

    /**
     * Do nothing. Sub classes should override this if needed
     */
    @Override
    public void startProcessingRequest(MailboxSession session) {
        // do nothing
    }

    @Override
    public List<MailboxPath> list(MailboxSession session) throws MailboxException {
        return block(mailboxSessionMapperFactory.getMailboxMapper(session)
            .list()
            .map(Mailbox::generateAssociatedPath)
            .distinct()
            .collect(ImmutableList.toImmutableList()));
    }

    @Override
    public boolean hasRight(MailboxPath mailboxPath, Right right, MailboxSession session) throws MailboxException {
        return storeRightManager.hasRight(mailboxPath, right, session);
    }

    @Override
    public Publisher<Boolean> hasRightReactive(MailboxPath mailboxPath, Right right, MailboxSession session) {
        return storeRightManager.hasRightReactive(mailboxPath, right, session);
    }

    @Override
    public boolean hasRight(Mailbox mailbox, Right right, MailboxSession session) throws MailboxException {
        return storeRightManager.hasRight(mailbox, right, session);
    }

    @Override
    public boolean hasRight(MailboxId mailboxId, Right right, MailboxSession session) throws MailboxException {
        return storeRightManager.hasRight(mailboxId, right, session);
    }

    @Override
    public Rfc4314Rights myRights(MailboxPath mailboxPath, MailboxSession session) throws MailboxException {
        return storeRightManager.myRights(mailboxPath, session);
    }

    @Override
    public Publisher<Rfc4314Rights> myRightsReactive(MailboxPath mailboxPath, MailboxSession session) {
        return storeRightManager.myRightsReactive(mailboxPath, session);
    }

    @Override
    public Mono<Rfc4314Rights> myRights(MailboxId mailboxId, MailboxSession session) {
        return storeRightManager.myRights(mailboxId, session);
    }

    @Override
    public Rfc4314Rights myRights(Mailbox mailbox, MailboxSession session) {
        return storeRightManager.myRights(mailbox, session);
    }

    @Override
    public List<Rfc4314Rights> listRights(MailboxPath mailboxPath, MailboxACL.EntryKey key, MailboxSession session) throws MailboxException {
        return storeRightManager.listRights(mailboxPath, key, session);
    }

    @Override
    public List<Rfc4314Rights> listRights(Mailbox mailbox, MailboxACL.EntryKey identifier, MailboxSession session) throws MailboxException {
        return storeRightManager.listRights(mailbox, identifier, session);
    }

    @Override
    public MailboxACL listRights(MailboxPath mailboxPath, MailboxSession session) throws MailboxException {
        return storeRightManager.listRights(mailboxPath, session);
    }

    @Override
    public Publisher<MailboxACL> listRightsReactive(MailboxPath mailboxPath, MailboxSession session) {
        return storeRightManager.listRightsReactive(mailboxPath, session);
    }

    @Override
    public MailboxACL listRights(MailboxId mailboxId, MailboxSession session) throws MailboxException {
        return storeRightManager.listRights(mailboxId, session);
    }

    @Override
    public Publisher<MailboxACL> listRightsReactive(MailboxId mailboxId, MailboxSession session) {
        return storeRightManager.listRightsReactive(mailboxId, session);
    }

    @Override
    public void applyRightsCommand(MailboxPath mailboxPath, MailboxACL.ACLCommand mailboxACLCommand, MailboxSession session) throws MailboxException {
        storeRightManager.applyRightsCommand(mailboxPath, mailboxACLCommand, session);
    }

    @Override
    public Publisher<Void> applyRightsCommandReactive(MailboxPath mailboxPath, MailboxACL.ACLCommand mailboxACLCommand, MailboxSession session) {
        return storeRightManager.applyRightsCommandReactive(mailboxPath, mailboxACLCommand, session);
    }

    @Override
    public void applyRightsCommand(MailboxId mailboxId, MailboxACL.ACLCommand mailboxACLCommand, MailboxSession session) throws MailboxException {
        storeRightManager.applyRightsCommand(mailboxId, mailboxACLCommand, session);
    }

    @Override
    public void restoreRights(MailboxId mailboxId, MailboxACL.ACLCommand mailboxACLCommand, MailboxSession session) throws MailboxException {
        storeRightManager.restoreRights(mailboxId, mailboxACLCommand, session);
    }

    @Override
    public void setRights(MailboxPath mailboxPath, MailboxACL mailboxACL, MailboxSession session) throws MailboxException {
        storeRightManager.setRights(mailboxPath, mailboxACL, session);
    }

    @Override
    public void setRights(MailboxId mailboxId, MailboxACL mailboxACL, MailboxSession session) throws MailboxException {
        storeRightManager.setRights(mailboxId, mailboxACL, session);
    }

    @Override
    public List<MailboxAnnotation> getAllAnnotations(MailboxPath mailboxPath, MailboxSession session) throws MailboxException {
        return annotationManager.getAllAnnotations(mailboxPath, session);
    }

    @Override
    public Publisher<MailboxAnnotation> getAllAnnotationsReactive(MailboxPath mailboxPath, MailboxSession session) {
        return annotationManager.getAllAnnotationsReactive(mailboxPath, session);
    }

    @Override
    public List<MailboxAnnotation> getAnnotationsByKeys(MailboxPath mailboxPath, MailboxSession session, Set<MailboxAnnotationKey> keys)
        throws MailboxException {
        return annotationManager.getAnnotationsByKeys(mailboxPath, session, keys);
    }

    @Override
    public Publisher<MailboxAnnotation> getAnnotationsByKeysReactive(MailboxPath mailboxPath, MailboxSession session, Set<MailboxAnnotationKey> keys) {
        return annotationManager.getAnnotationsByKeysReactive(mailboxPath, session, keys);
    }

    @Override
    public void updateAnnotations(MailboxPath mailboxPath, MailboxSession session, List<MailboxAnnotation> mailboxAnnotations)
        throws MailboxException {
        annotationManager.updateAnnotations(mailboxPath, session, mailboxAnnotations);
    }

    @Override
    public Publisher<Void> updateAnnotationsReactive(MailboxPath mailboxPath, MailboxSession session, List<MailboxAnnotation> mailboxAnnotations) {
        return annotationManager.updateAnnotationsReactive(mailboxPath, session, mailboxAnnotations);
    }


    @Override
    public boolean hasCapability(MailboxCapabilities capability) {
        return getSupportedMailboxCapabilities().contains(capability);
    }

    @Override
    public List<MailboxAnnotation> getAnnotationsByKeysWithOneDepth(MailboxPath mailboxPath, MailboxSession session,
                                                                    Set<MailboxAnnotationKey> keys) throws MailboxException {
        return annotationManager.getAnnotationsByKeysWithOneDepth(mailboxPath, session, keys);
    }

    @Override
    public Publisher<MailboxAnnotation> getAnnotationsByKeysWithOneDepthReactive(MailboxPath mailboxPath, MailboxSession session, Set<MailboxAnnotationKey> keys) {
        return annotationManager.getAnnotationsByKeysWithOneDepthReactive(mailboxPath, session, keys);
    }

    @Override
    public List<MailboxAnnotation> getAnnotationsByKeysWithAllDepth(MailboxPath mailboxPath, MailboxSession session,
                                                                    Set<MailboxAnnotationKey> keys) throws MailboxException {
        return annotationManager.getAnnotationsByKeysWithAllDepth(mailboxPath, session, keys);
    }

    @Override
    public Publisher<MailboxAnnotation> getAnnotationsByKeysWithAllDepthReactive(MailboxPath mailboxPath, MailboxSession session, Set<MailboxAnnotationKey> keys) {
        return annotationManager.getAnnotationsByKeysWithAllDepthReactive(mailboxPath, session, keys);
    }

    @Override
    public boolean hasChildren(MailboxPath mailboxPath, MailboxSession session) throws MailboxException {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        return block(mapper.findMailboxByPath(mailboxPath)
            .flatMap(mailbox -> mapper.hasChildren(mailbox, session.getPathDelimiter())));
    }

    @Override
    public Publisher<Boolean> hasChildrenReactive(MailboxPath mailboxPath, MailboxSession session) {
        MailboxMapper mapper = mailboxSessionMapperFactory.getMailboxMapper(session);
        return mapper.findMailboxByPath(mailboxPath)
            .flatMap(mailbox -> mapper.hasChildren(mailbox, session.getPathDelimiter()));
    }
}
