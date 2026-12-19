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

package org.apache.james.imap.processor.base;

import static io.vavr.API.$;
import static io.vavr.API.Case;
import static io.vavr.API.Match;
import static io.vavr.Predicates.instanceOf;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;
import java.util.stream.Stream;

import jakarta.mail.Flags;
import jakarta.mail.Flags.Flag;

import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.events.EventBus;
import org.apache.james.events.EventListener;
import org.apache.james.events.Registration;
import org.apache.james.imap.api.process.SelectedMailbox;
import org.apache.james.mailbox.ApplicableFlagBuilder;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.NullableMessageSequenceNumber;
import org.apache.james.mailbox.acl.MailboxACLResolver;
import org.apache.james.mailbox.acl.UnionMailboxACLResolver;
import org.apache.james.mailbox.events.MailboxEvents.Added;
import org.apache.james.mailbox.events.MailboxEvents.Expunged;
import org.apache.james.mailbox.events.MailboxEvents.FlagsUpdated;
import org.apache.james.mailbox.events.MailboxEvents.MailboxACLUpdated;
import org.apache.james.mailbox.events.MailboxEvents.MailboxDeletion;
import org.apache.james.mailbox.events.MailboxEvents.MailboxEvent;
import org.apache.james.mailbox.events.MailboxEvents.MailboxRenamed;
import org.apache.james.mailbox.events.MailboxEvents.MessageEvent;
import org.apache.james.mailbox.events.MailboxIdRegistrationKey;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageMetaData;
import org.apache.james.mailbox.model.SearchQuery;
import org.apache.james.mailbox.model.UpdatedFlags;
import org.reactivestreams.Publisher;

import com.github.fge.lambdas.Throwing;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSortedSet;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Default implementation of {@link SelectedMailbox}
 */
public class SelectedMailboxImpl implements SelectedMailbox, EventListener.ReactiveEventListener {
    private static final Void VOID = null;
    private static final Flag UNINTERESTING_FLAGS = Flag.RECENT;
    private static final MailboxACLResolver ACL_RESOLVER = new UnionMailboxACLResolver();

    @VisibleForTesting
    static class ApplicableFlags {
        static ApplicableFlags from(Flags flags) {
            boolean updated = false;
            return new ApplicableFlags(flags, updated);
        }

        private final Flags flags;
        private final boolean updated;

        private ApplicableFlags(Flags flags, boolean updated) {
            this.flags = flags;
            this.updated = updated;
        }

        public ApplicableFlags ackUpdates() {
            return new ApplicableFlags(flags, false);
        }

        public Flags flags() {
            return new Flags(flags);
        }

        public boolean updated() {
            return updated;
        }

        public ApplicableFlags updateWithNewFlags(Flags newFlags) {
            return updateWithNewFlags(Stream.of(newFlags));
        }

        /**
         * The user flags already announced are kept. The new ones are added in alphabetical order up to the limit, and the others
         * are ignored: they are not reported as an update.
         */
        public ApplicableFlags updateWithNewFlags(Stream<Flags> newFlags) {
            Flags updatedFlags = flags();
            int missingUserFlags = ApplicableFlagBuilder.MAX_APPLICABLE_USER_FLAGS - updatedFlags.getUserFlags().length;
            SortedMap<String, String> candidates = new TreeMap<>();

            newFlags.forEach(someFlags -> {
                for (Flag systemFlag : someFlags.getSystemFlags()) {
                    updatedFlags.add(systemFlag);
                }
                if (missingUserFlags > 0) {
                    for (String userFlag : someFlags.getUserFlags()) {
                        if (ApplicableFlagBuilder.isKeyword(userFlag)) {
                            candidates.put(ApplicableFlagBuilder.caseInsensitive(userFlag), userFlag);
                        }
                    }
                }
            });
            // \RECENT is not a applicable flag in imap so remove it
            // from the list
            updatedFlags.remove(Flag.RECENT);

            List<String> newUserFlags = candidates.values().stream()
                .filter(userFlag -> !flags.contains(userFlag))
                .limit(Math.max(0, missingUserFlags))
                .collect(ImmutableList.toImmutableList());
            newUserFlags.forEach(updatedFlags::add);

            return new ApplicableFlags(updatedFlags, updated || !newUserFlags.isEmpty());
        }
    }

    private record CachedMessageManager(MessageManager messageManager, Instant cachedAt) {

    }

    private record MessageManagerCache(long version, Optional<CachedMessageManager> cached) {
        MessageManagerCache invalidate() {
            return new MessageManagerCache(version + 1, Optional.empty());
        }
    }

    private final AtomicReference<Registration> registration = new AtomicReference<>();
    private final MailboxManager mailboxManager;
    private final MessageManager messageManager;
    private final MailboxId mailboxId;
    private final EventBus eventBus;
    private final MailboxSession mailboxSession;
    private final UidMsnConverter uidMsnConverter;
    private final Set<MessageUid> recentUids = new TreeSet<>();
    private final Set<MessageUid> flagUpdateUids = new TreeSet<>();
    private final Set<MessageUid> expungedUids = new TreeSet<>();
    private final StampedLock applicableFlagsLock = new StampedLock();
    private final AtomicReference<ReactiveEventListener> idleEventListener = new AtomicReference<>();
    private final AtomicBoolean recentUidRemoved = new AtomicBoolean(false);
    private final AtomicBoolean isDeletedByOtherSession = new AtomicBoolean(false);
    private final AtomicBoolean sizeChanged = new AtomicBoolean(false);
    private final AtomicBoolean silentFlagChanges = new AtomicBoolean(false);
    private final AtomicBoolean readOnly = new AtomicBoolean(false);
    private final AtomicBoolean readRightRevoked = new AtomicBoolean(false);
    private ApplicableFlags applicableFlags = ApplicableFlags.from(new Flags());
    private final Duration messageManagerCacheTtl;
    private final Clock clock;
    private final AtomicReference<MessageManagerCache> messageManagerCache;

    public SelectedMailboxImpl(MailboxManager mailboxManager, EventBus eventBus, MailboxSession session, MessageManager messageManager) {
        this(mailboxManager, eventBus, session, messageManager, Duration.ZERO, Clock.systemUTC());
    }

    public SelectedMailboxImpl(MailboxManager mailboxManager, EventBus eventBus, MailboxSession session, MessageManager messageManager,
                               Duration messageManagerCacheTtl, Clock clock) {
        this.eventBus = eventBus;
        this.mailboxManager = mailboxManager;
        this.messageManager = messageManager;
        this.mailboxSession = session;
        this.uidMsnConverter = new UidMsnConverter();
        this.mailboxId = messageManager.getId();
        this.messageManagerCacheTtl = messageManagerCacheTtl;
        this.clock = clock;
        this.messageManagerCache = new AtomicReference<>(new MessageManagerCache(0, Optional.of(messageManager)
            .filter(any -> isMessageManagerCacheEnabled())
            .map(manager -> new CachedMessageManager(manager, clock.instant()))));
    }

    public Mono<Void> finishInit() throws MailboxException {
        // Ignore events from our session
        setSilentFlagChanges(true);

        return Mono.from(eventBus.register(this, new MailboxIdRegistrationKey(mailboxId)))
                .doOnNext(this.registration::set)
            .then(messageManager.getApplicableFlagsReactive(mailboxSession)
                .doOnNext(flags -> {
                    long stamp = applicableFlagsLock.writeLock();
                    applicableFlags = applicableFlags.updateWithNewFlags(flags);
                    applicableFlagsLock.unlockWrite(stamp);
                }))
            .then(Flux.from(messageManager.search(SearchQuery.of(SearchQuery.all()), mailboxSession))
                .collect(ImmutableList.toImmutableList())
                .doOnNext(uidMsnConverter::addAll))
            .then();
    }

    @Override
    public void registerIdle(ReactiveEventListener idle) {
        idleEventListener.set(idle);
    }

    @Override
    public void unregisterIdle() {
        idleEventListener.set(null);
    }

    @Override
    public void unregisterIdle(ReactiveEventListener listener) {
        idleEventListener.compareAndSet(listener, null);
    }

    @Override
    public boolean isIdling() {
        return idleEventListener.get() != null;
    }

    @Override
    public Optional<MessageUid> getFirstUid() {
        return uidMsnConverter.getFirstUid();
    }

    @Override
    public Optional<MessageUid> getLastUid() {
        return uidMsnConverter.getLastUid();
    }

    @Override
    public List<MessageUid> allUids() {
        return uidMsnConverter.allUids();
    }

    @Override
    public boolean compactUponInactivity(CompactionSettings settings) {
        return uidMsnConverter.compress(settings.minMessages(), settings.uncompressedMessages());
    }

    @Override
    public boolean canCompactUponInactivity(CompactionSettings settings) {
        return uidMsnConverter.isCompressionCandidate(settings.minMessages());
    }

    @Override
    public Mono<Void> deselect() {
        return Mono.from(
            Optional.ofNullable(registration.get())
                .map(Registration::unregister)
                .orElse(Mono.empty()))
            .then(Mono.fromRunnable(this::clearInternalStructures)
                .subscribeOn(Schedulers.boundedElastic()))
            .then();
    }

    private synchronized void clearInternalStructures() {
        idleEventListener.set(null);
        uidMsnConverter.clear();
        flagUpdateUids.clear();

        expungedUids.clear();
        recentUids.clear();
    }

    @Override
    public Mono<MessageManager> messageManager() {
        if (!isMessageManagerCacheEnabled()) {
            return readMessageManager();
        }
        return Mono.defer(() -> {
            Instant now = clock.instant();
            MessageManagerCache cache = messageManagerCache.get();
            return cache.cached()
                .filter(cached -> now.isBefore(cached.cachedAt().plus(messageManagerCacheTtl)))
                .map(CachedMessageManager::messageManager)
                .map(Mono::just)
                .orElseGet(() -> readMessageManager()
                    .doOnNext(manager -> cacheMessageManager(manager, cache.version())));
        });
    }

    private Mono<MessageManager> readMessageManager() {
        return Mono.from(mailboxManager.getMailboxReactive(mailboxId, mailboxSession));
    }

    private void cacheMessageManager(MessageManager messageManager, long version) {
        CachedMessageManager cached = new CachedMessageManager(messageManager, clock.instant());
        messageManagerCache.updateAndGet(cache -> {
            if (cache.version() == version) {
                return new MessageManagerCache(version, Optional.of(cached));
            }
            // An event changed the mailbox while it was read
            return cache;
        });
    }

    private boolean isMessageManagerCacheEnabled() {
        return messageManagerCacheTtl.isPositive();
    }

    private void invalidateMessageManagerCache() {
        messageManagerCache.updateAndGet(MessageManagerCache::invalidate);
    }

    @Override
    public boolean isReadOnly() {
        return readOnly.get();
    }

    @Override
    public void setReadOnly(boolean readOnly) {
        this.readOnly.set(readOnly);
    }

    @Override
    public synchronized boolean removeRecent(MessageUid uid) {
        final boolean result = recentUids.remove(uid);
        if (result) {
            recentUidRemoved.set(true);
        }
        return result;
    }

    @Override
    public synchronized boolean addRecent(MessageUid uid) {
        return recentUids.add(uid);
    }

    @Override
    public synchronized Collection<MessageUid> getRecent() {
        checkExpungedRecents();
        return new ArrayList<>(recentUids);
    }

    @Override
    public synchronized int recentCount() {
        checkExpungedRecents();
        return recentUids.size();
    }

    @Override
    public Mono<MailboxPath> getPathReactive() {
        return Mono.from(mailboxManager.getMailboxReactive(mailboxId, mailboxSession))
            .map(Throwing.function(MessageManager::getMailboxPath));
    }

    @Override
    public MailboxId getMailboxId() {
        return mailboxId;
    }

    private void checkExpungedRecents() {
        for (MessageUid uid : expungedUids) {
            removeRecent(uid);
        }
    }

    @Override
    public synchronized boolean isRecent(MessageUid uid) {
        return recentUids.contains(uid);
    }

    @Override
    public boolean isRecentUidRemoved() {
        return recentUidRemoved.get();
    }

    @Override
    public void resetRecentUidRemoved() {
        recentUidRemoved.set(false);
    }

    @Override
    public synchronized void resetEvents(Collection<MessageUid> reportedFlagUpdateUids) {
        flagUpdateUids.removeAll(reportedFlagUpdateUids);
        isDeletedByOtherSession.set(false);
    }

    @Override
    public NullableMessageSequenceNumber remove(MessageUid uid) {
        return uidMsnConverter.getAndRemove(uid);
    }

    private boolean interestingFlags(UpdatedFlags updated) {
        boolean result;
        final Iterator<Flags.Flag> it = updated.modifiedSystemFlags().iterator();
        if (it.hasNext()) {
            final Flags.Flag flag = it.next();
            result = !flag.equals(UNINTERESTING_FLAGS);
        } else {
            result = false;
        }
        // See if we need to check the user flags
        if (!result) {
            final Iterator<String> userIt = updated.userFlagIterator();
            result = userIt.hasNext();
        }
        return result;
    }
    
    @Override
    public synchronized void resetExpungedUids(Collection<MessageUid> reportedExpungedUids) {
        // The reported expunged messages are no longer \Recent: forget them before forgetting their expunged UIDs
        reportedExpungedUids.forEach(this::removeRecent);
        expungedUids.removeAll(reportedExpungedUids);
    }

    /**
     * Sets whether changes from current session should be ignored.
     * 
     * @param silentFlagChanges
     *            true if any flag changes from current session should be
     *            ignored, false otherwise
     */
    public final void setSilentFlagChanges(boolean silentFlagChanges) {
        this.silentFlagChanges.set(silentFlagChanges);
    }

    /**
     * Has the size of the mailbox changed?
     * 
     * @return true if new messages have been added, false otherwise
     */

    @Override
    public final boolean isSizeChanged() {
        return sizeChanged.get();
    }

    @Override
    public final boolean getAndResetSizeChanged() {
        return sizeChanged.getAndSet(false);
    }

    /**
     * Is the mailbox deleted?
     * 
     * @return true when the mailbox has been deleted by another session, false
     *         otherwise
     */

    @Override
    public final boolean isDeletedByOtherSession() {
        return isDeletedByOtherSession.get();
    }

    /**
     * Return a unmodifiable {@link Collection} of uids which have updated flags
     */
    @Override
    public synchronized Collection<MessageUid> flagUpdateUids() {
        // copy the TreeSet to fix possible
        // java.util.ConcurrentModificationException
        // See IMAP-278
        return ImmutableSortedSet.copyOf(flagUpdateUids);
    }

    @Override
    public synchronized Collection<MessageUid> expungedUids() {
        // copy the TreeSet to fix possible
        // java.util.ConcurrentModificationException
        // See IMAP-278
        return ImmutableSortedSet.copyOf(expungedUids);
    }

    @Override
    public Flags getApplicableFlags() {
        return applicableFlags.flags();
    }

    
    @Override
    public boolean hasNewApplicableFlags() {
        return applicableFlags.updated();
    }

    
    @Override
    public void resetNewApplicableFlags() {
        long stamp = applicableFlagsLock.writeLock();
        applicableFlags = applicableFlags.ackUpdates();
        applicableFlagsLock.unlockWrite(stamp);
    }

    @Override
    public Publisher<Void> reactiveEvent(Event event) {
        return Mono.fromRunnable(() -> synchronizedEvent(event))
            .subscribeOn(Schedulers.boundedElastic())
            .then(Mono.fromCallable(idleEventListener::get)
                .flatMap(listener -> Mono.from(listener.reactiveEvent(event))));
    }

    private synchronized void synchronizedEvent(Event event) {
        if (event instanceof MailboxEvent) {
            MailboxEvent mailboxEvent = (MailboxEvent) event;
            mailboxEvent(mailboxEvent);
        }
    }

    private void mailboxEvent(MailboxEvent mailboxEvent) {
        // Check if the event was for the mailbox we are observing
        if (mailboxEvent.getMailboxId().equals(getMailboxId())) {
            if (mailboxEvent instanceof MailboxDeletion || mailboxEvent instanceof MailboxACLUpdated || mailboxEvent instanceof MailboxRenamed) {
                // Whatever the session: the cached mailbox, its path and its rights may be stale
                invalidateMessageManagerCache();
            }
            if (readRightRevoked.get() && !(mailboxEvent instanceof MailboxDeletion)) {
                // The user may no longer read this mailbox: its updates must not reach him
                return;
            }
            Match(mailboxEvent).of(
                Case($(instanceOf(Added.class)),
                    this::handleAddition),
                Case($(instanceOf(FlagsUpdated.class)),
                    this::handleFlagsUpdates),
                Case($(instanceOf(Expunged.class)),
                    this::handleMailboxExpunge),
                Case($(instanceOf(MailboxDeletion.class)),
                    this::handleMailboxDeletion),
                Case($(instanceOf(MailboxACLUpdated.class)),
                    this::handleAclUpdate),
                Case($(), VOID)
            );
        }
    }

    private Void handleMailboxDeletion(MailboxDeletion mailboxDeletion) {
        if (isFromOtherSession(mailboxDeletion)) {
            isDeletedByOtherSession.set(true);
        }
        return VOID;
    }

    private boolean isFromOtherSession(MailboxEvent mailboxDeletion) {
        return mailboxDeletion.getSessionId() != mailboxSession.getSessionId();
    }

    private Void handleAclUpdate(MailboxACLUpdated aclUpdated) {
        if (aclUpdated.getMailboxPath().belongsTo(mailboxSession)) {
            return VOID;
        }
        Username owner = aclUpdated.getMailboxPath().getUser();
        if (canRead(aclUpdated.getAclDiff().getOldACL(), owner) && !canRead(aclUpdated.getAclDiff().getNewACL(), owner)) {
            readRightRevoked.set(true);
        }
        return VOID;
    }

    private boolean canRead(MailboxACL acl, Username owner) {
        // Effective rights, as the store resolves them: anyone, authenticated and negative entries apply
        try {
            return ACL_RESOLVER.resolveRights(mailboxSession.getUser(), acl, owner)
                .contains(MailboxACL.Right.Read);
        } catch (UnsupportedRightException e) {
            return false;
        }
    }

    private Void handleMailboxExpunge(MessageEvent messageEvent) {
        expungedUids.addAll(messageEvent.getUids());
        return VOID;
    }

    private Void handleFlagsUpdates(FlagsUpdated updated) {
        List<UpdatedFlags> uFlags = updated.getUpdatedFlags();
        if (isFromOtherSession(updated) || !silentFlagChanges.get()) {

            for (UpdatedFlags u : uFlags) {
                if (interestingFlags(u)) {
                    flagUpdateUids.add(u.getUid());
                }
            }
        }

        // We need to add the UID of the message to the recent
        // list if we receive an flag update which contains a
        // \RECENT flag
        // See IMAP-287
        List<UpdatedFlags> uflags = updated.getUpdatedFlags();
        for (UpdatedFlags u : uflags) {
            if (u.modifiedSystemFlags().contains(Flag.RECENT)) {
                recentUids.add(u.getUid());
            }
        }
        long stamp = applicableFlagsLock.writeLock();
        applicableFlags = updateApplicableFlags(applicableFlags, updated);
        applicableFlagsLock.unlock(stamp);
        return VOID;
    }

    private Void handleAddition(Added added) {
        uidMsnConverter.addAll(added.getUids());
        recentUids.addAll(added.getUids());
        sizeChanged.set(true);
        long stamp = applicableFlagsLock.writeLock();
        applicableFlags = updateApplicableFlags(applicableFlags, added);
        applicableFlagsLock.unlockWrite(stamp);
        return VOID;
    }

    @VisibleForTesting
    static ApplicableFlags updateApplicableFlags(ApplicableFlags applicableFlags, FlagsUpdated flagsUpdated) {
        return applicableFlags.updateWithNewFlags(flagsUpdated.getUpdatedFlags().stream()
            .map(UpdatedFlags::getNewFlags));
    }

    @VisibleForTesting
    static ApplicableFlags updateApplicableFlags(ApplicableFlags applicableFlags, Added added) {
        return applicableFlags.updateWithNewFlags(added.getAdded().values().stream()
            .map(MessageMetaData::getFlags));
    }

    @Override
    public NullableMessageSequenceNumber msn(MessageUid uid) {
        return uidMsnConverter.getMsn(uid);
    }

    @Override
    public Optional<MessageUid> uid(int msn) {
        if (msn == NO_SUCH_MESSAGE) {
            return Optional.empty();
        }

        return uidMsnConverter.getUid(msn);
    }

    
    @Override
    public long existsCount() {
        return uidMsnConverter.getNumMessage();
    }
}
