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
package org.apache.james.imap.processor;

import java.io.Closeable;
import java.io.IOException;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import jakarta.mail.Flags;

import org.apache.james.imap.api.ImapConstants;
import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.message.Capability;
import org.apache.james.imap.api.message.IdRange;
import org.apache.james.imap.api.message.MessageFlags;
import org.apache.james.imap.api.message.UidRange;
import org.apache.james.imap.api.message.request.ImapRequest;
import org.apache.james.imap.api.message.response.ImapResponseMessage;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.message.response.StatusResponse.ResponseCode;
import org.apache.james.imap.api.message.response.StatusResponseFactory;
import org.apache.james.imap.api.process.ImapProcessor;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.api.process.SelectedMailbox;
import org.apache.james.imap.main.DeniedAccessOnSharedMailboxException;
import org.apache.james.imap.main.InboxChildResolver;
import org.apache.james.imap.message.response.ExistsResponse;
import org.apache.james.imap.message.response.ExpungeResponse;
import org.apache.james.imap.message.response.FetchResponse;
import org.apache.james.imap.message.response.FlagsResponse;
import org.apache.james.imap.message.response.RecentResponse;
import org.apache.james.imap.message.response.VanishedResponse;
import org.apache.james.imap.processor.base.AbstractProcessor;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageManager.MailboxMetaData;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.ModSeq;
import org.apache.james.mailbox.NullableMessageSequenceNumber;
import org.apache.james.mailbox.exception.InsufficientRightsException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MessageRangeException;
import org.apache.james.mailbox.exception.OverQuotaException;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.MessageRange.Type;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.util.ReactorUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Range;
import com.google.common.collect.RangeSet;
import com.google.common.collect.TreeRangeSet;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public abstract class AbstractMailboxProcessor<R extends ImapRequest> extends AbstractProcessor<R> {
    private static final Logger LOGGER = LoggerFactory.getLogger(AbstractMailboxProcessor.class);

    public static final String IMAP_PREFIX = "IMAP-";
    private final MailboxManager mailboxManager;
    private final StatusResponseFactory factory;
    private final MetricFactory metricFactory;

    public AbstractMailboxProcessor(Class<R> acceptableClass, MailboxManager mailboxManager, StatusResponseFactory factory,
                                    MetricFactory metricFactory) {
        super(acceptableClass);
        this.mailboxManager = mailboxManager;
        this.factory = factory;
        this.metricFactory = metricFactory;
    }

    @Override
    protected final Mono<Void> doProcess(R acceptableMessage, Responder responder, ImapSession session) {
        if (acceptableMessage.getCommand().validForState(session.getState())) {
            MailboxSession mailboxSession = session.getMailboxSession();

            return Mono.from(metricFactory.decoratePublisherWithTimerMetric(IMAP_PREFIX + acceptableMessage.getCommand().getName(),
                mailboxManager.manageProcessing(
                    // Defer: exceptions thrown while building the processing (eg resolving the mailbox path) must be
                    // turned into NO responses like the ones the processing signals
                    Mono.defer(() -> processRequestReactive(acceptableMessage, session, responder))
                        .onErrorResume(DeniedAccessOnSharedMailboxException.class, e -> {
                            no(acceptableMessage, responder, HumanReadableText.DENIED_SHARED_MAILBOX);
                            return Mono.empty();
                        })
                        .onErrorResume(InsufficientRightsException.class, e -> {
                            no(acceptableMessage, responder, HumanReadableText.UNSUFFICIENT_RIGHTS);
                            return ReactorUtils.logAsMono(() -> LOGGER.warn("Processing failed due to insufficient rights", e));
                        })
                        .onErrorResume(OverQuotaException.class, e -> {
                            no(acceptableMessage, responder, HumanReadableText.FAILURE_OVERQUOTA, StatusResponse.ResponseCode.overQuota());
                            return ReactorUtils.logAsMono(() -> LOGGER.info("Processing failed due to quota restriction", e));
                        })
                        .onErrorResume(e -> {
                            no(acceptableMessage, responder, HumanReadableText.GENERIC_FAILURE_DURING_PROCESSING);
                            return ReactorUtils.logAsMono(() -> LOGGER.error("Unexpected error during IMAP processing", e));
                        }), mailboxSession)));
        } else {
            ImapResponseMessage response = factory.taggedNo(acceptableMessage.getTag(), acceptableMessage.getCommand(), HumanReadableText.INVALID_COMMAND);
            responder.respond(response);
            return Mono.empty();
        }
    }

    protected void flags(Responder responder, SelectedMailbox selected) {
        responder.respond(new FlagsResponse(selected.getApplicableFlags()));
    }

    protected void permanentFlags(Responder responder, Flags mailboxPermanentFlags, SelectedMailbox selected, MailboxSession mailboxSession) {
        Flags permanentFlags = grantedPermanentFlags(mailboxPermanentFlags, selected, mailboxSession);
        if (permanentFlags.contains(Flags.Flag.USER)) {
            for (String keyword : selected.getApplicableFlags().getUserFlags()) {
                if (MessageFlags.isKeyword(keyword)) {
                    permanentFlags.add(keyword);
                }
            }
        }
        final StatusResponse untaggedOk = factory.untaggedOk(HumanReadableText.permanentFlags(permanentFlags), ResponseCode.permanentFlags(permanentFlags));
        responder.respond(untaggedOk);
    }
    
    /**
     * RFC 9051 section 7.1: PERMANENTFLAGS lists the flags the client can change permanently. None in a mailbox
     * selected read-only, and only those its rights allow otherwise (RFC 4314 section 4: \Seen needs the 's'
     * right, \Deleted the 't' right, the other flags and the keywords the 'w' right).
     */
    private Flags grantedPermanentFlags(Flags permanentFlags, SelectedMailbox selected, MailboxSession mailboxSession) {
        if (selected.isReadOnly()) {
            return new Flags();
        }
        MailboxACL.Rfc4314Rights rights;
        try {
            rights = getMailboxManager().myRights(selected.getMessageManager().getMailboxEntity(), mailboxSession);
        } catch (MailboxException e) {
            LOGGER.warn("Could not read the rights on mailbox {}", selected.getMailboxId().serialize(), e);
            return new Flags();
        }
        Flags granted = new Flags();
        grantIf(granted, permanentFlags, Flags.Flag.SEEN, rights.contains(MailboxACL.Right.WriteSeenFlag));
        grantIf(granted, permanentFlags, Flags.Flag.DELETED, rights.contains(MailboxACL.Right.DeleteMessages));
        if (rights.contains(MailboxACL.Right.Write)) {
            grantIf(granted, permanentFlags, Flags.Flag.ANSWERED, true);
            grantIf(granted, permanentFlags, Flags.Flag.FLAGGED, true);
            grantIf(granted, permanentFlags, Flags.Flag.DRAFT, true);
            grantIf(granted, permanentFlags, Flags.Flag.USER, true);
            for (String userFlag : permanentFlags.getUserFlags()) {
                granted.add(userFlag);
            }
        }
        return granted;
    }

    private void grantIf(Flags granted, Flags permanentFlags, Flags.Flag flag, boolean hasRight) {
        if (hasRight && permanentFlags.contains(flag)) {
            granted.add(flag);
        }
    }

    protected Mono<Void> unsolicitedResponses(ImapSession session, ImapProcessor.Responder responder, boolean useUids) {
        return unsolicitedResponses(session, responder, false, useUids);
    }

    /**
     * Sends any unsolicited responses to the client, such as EXISTS and FLAGS
     * responses when the selected mailbox is modified by another user.
     */
    protected Mono<Void> unsolicitedResponses(ImapSession session, ImapProcessor.Responder responder, boolean omitExpunged, boolean useUid) {
        final SelectedMailbox selected = session.getSelected();
        if (selected == null) {
            LOGGER.debug("No mailbox selected");
            return Mono.empty();
        } else {
            return unsolicitedResponses(session, responder, selected, omitExpunged, useUid);
        }
    }

    private Mono<Void> unsolicitedResponses(ImapSession session, ImapProcessor.Responder responder, SelectedMailbox selected, boolean omitExpunged, boolean useUid) {
        return Mono.fromRunnable(() -> {
            boolean sizeChanged = selected.getAndResetSizeChanged();
            // New message response
            if (sizeChanged) {
                addExistsResponses(selected, responder);
            }
            // Expunged messages
            if (!omitExpunged) {
                final Collection<MessageUid> expungedUids = selected.expungedUids();
                if (!expungedUids.isEmpty()) {
                    // Check if QRESYNC was enabled. If so we MUST use VANISHED responses
                    if (EnableProcessor.getEnabledCapabilities(session).contains(ImapConstants.SUPPORTS_QRESYNC)) {
                        addVanishedResponse(selected, expungedUids, responder);
                    } else {
                        addExpungedResponses(selected, expungedUids, responder);
                    }
                    // Only reset the events if we send the EXPUNGE or VANISHED responses. See IMAP-286
                    selected.resetExpungedUids(expungedUids);
                }

            }
            if (sizeChanged || (selected.isRecentUidRemoved() && !omitExpunged)) {
                addRecentResponses(selected, responder);
                selected.resetRecentUidRemoved();
            }
        })
            .then(Mono.defer(() -> {
                Collection<MessageUid> flagUpdateUids = selected.flagUpdateUids();
                return addFlagsResponses(session, selected, responder, useUid, flagUpdateUids)
                    .then(Mono.fromRunnable(() -> selected.resetEvents(flagUpdateUids)));
            }));
    }

    private void addExpungedResponses(SelectedMailbox selected, Collection<MessageUid> expungedUids, ImapProcessor.Responder responder) {
        for (MessageUid uid : expungedUids) {

            // we need to remove the message in the loop to the sequence numbers
            // are updated correctly.
            // See 7.4.1. EXPUNGE Response
            final NullableMessageSequenceNumber msn = selected.remove(uid);
            ExpungeResponse response = new ExpungeResponse(msn);
            responder.respond(response);
        }
    }
    
    private void addVanishedResponse(SelectedMailbox selected, Collection<MessageUid> expungedUids, ImapProcessor.Responder responder) {
        for (MessageUid uid : expungedUids) {
            selected.remove(uid);
        }
        UidRange[] uidRange = uidRanges(MessageRange.toRanges(expungedUids));
        responder.respond(new VanishedResponse(uidRange, false));
    }
    
    private Mono<Void> addFlagsResponses(ImapSession session, SelectedMailbox selected, ImapProcessor.Responder responder, boolean useUid,
                                         Collection<MessageUid> flagUpdateUids) {
        MessageManager messageManager = selected.getMessageManager();
        MailboxSession mailboxSession = session.getMailboxSession();

        if (!flagUpdateUids.isEmpty()) {

            return Mono.fromRunnable(() -> addApplicableFlagResponse(session, selected, responder, useUid))
                .then(Flux.fromIterable(MessageRange.toRanges(flagUpdateUids))
                    .concatMap(range ->
                        addFlagsResponses(session, selected, responder, useUid, range, messageManager, mailboxSession))
                    .then()
                    .onErrorResume(MailboxException.class, e -> {
                        handleResponseException(responder, e, HumanReadableText.FAILURE_TO_LOAD_FLAGS, session);
                        return Mono.empty();
                    }));
        } else {
            return Mono.fromRunnable(() -> addApplicableFlagResponse(session, selected, responder, useUid));
        }
    }

    private void addApplicableFlagResponse(ImapSession session, SelectedMailbox selected, ImapProcessor.Responder responder, boolean useUid) {
        // To be lazily initialized only if needed, which is in minority of cases.
        MessageManager messageManager = selected.getMessageManager();
        MailboxSession mailboxSession = session.getMailboxSession();

        // Check if we need to send a FLAGS and PERMANENTFLAGS response before the FETCH response
        // This is the case if some new flag/keyword was used
        // See IMAP-303
        if (selected.hasNewApplicableFlags()) {
            // Acknowledge before reading the flags we send: a flag added afterwards is reported next time
            selected.resetNewApplicableFlags();
            flags(responder, selected);
            permanentFlags(responder, messageManager.getPermanentFlags(mailboxSession), selected, mailboxSession);
        }
    }
    
    private Mono<Void> addFlagsResponses(ImapSession session,
                                   SelectedMailbox selected,
                                   ImapProcessor.Responder responder,
                                   boolean useUid,
                                   MessageRange messageSet, MessageManager mailbox,
                                   MailboxSession mailboxSession) {
        final boolean qresyncEnabled = EnableProcessor.getEnabledCapabilities(session).contains(ImapConstants.SUPPORTS_QRESYNC);
        final boolean condstoreEnabled = EnableProcessor.getEnabledCapabilities(session).contains(ImapConstants.SUPPORTS_CONDSTORE);
        return Flux.from(
            mailbox.listMessagesMetadata(messageSet, mailboxSession))
            .doOnNext(Throwing.consumer(mr -> {
                MessageUid uid = mr.getComposedMessageId().getUid();
                selected.msn(uid).fold(() -> {
                    LOGGER.debug("No message found with uid {} in the uid<->msn mapping for mailbox {}. This may be because it was deleted by a concurrent session. So skip it..", uid, selected.getMailboxId().serialize());
                    // skip this as it was not found in the mapping
                    //
                    // See IMAP-346
                    return null;
                }, msn -> {

                    final Flags flags = mr.getFlags();
                    final MessageUid uidOut;
                    if (useUid || qresyncEnabled) {
                        uidOut = uid;
                    } else {
                        uidOut = null;
                    }
                    if (selected.isRecent(uid)) {
                        flags.add(Flags.Flag.RECENT);
                    } else {
                        flags.remove(Flags.Flag.RECENT);
                    }
                    final FetchResponse response;

                    // Check if we also need to return the MODSEQ in the response. This is true if CONDSTORE or
                    // if QRESYNC was enabled, and the mailbox supports the permant storage of mod-sequences
                    if (condstoreEnabled || qresyncEnabled) {
                        response = new FetchResponse(msn, flags, uidOut, null, mr.getModSeq(), null, null, null, null, null, null, null, null);
                    } else {
                        response = new FetchResponse(msn, flags, uidOut, null, null, null, null, null, null, null, null, null, null);
                    }
                    responder.respond(response);
                    return null;
                });
            })).then();
    }

    protected void condstoreEnablingCommand(ImapSession session, Responder responder, MailboxMetaData metaData, boolean sendHighestModSeq) {
        Set<Capability> enabled = EnableProcessor.getEnabledCapabilities(session);
        if (!enabled.contains(ImapConstants.SUPPORTS_CONDSTORE)) {
            if (sendHighestModSeq) {
                ModSeq highestModSeq = metaData.getHighestModSeq();

                StatusResponse untaggedOk = getStatusResponseFactory().untaggedOk(HumanReadableText.HIGHEST_MOD_SEQ, ResponseCode.highestModSeq(highestModSeq));
                responder.respond(untaggedOk);
            }
            enabled.add(ImapConstants.SUPPORTS_CONDSTORE);
        }
    }

    private void addRecentResponses(SelectedMailbox selected, ImapProcessor.Responder responder) {
        final int recentCount = selected.recentCount();
        RecentResponse response = new RecentResponse(recentCount);
        responder.respond(response);
    }

    private void addExistsResponses(SelectedMailbox selected, ImapProcessor.Responder responder) {
        final long existsCount = selected.existsCount();
        final ExistsResponse response = new ExistsResponse(existsCount);
        responder.respond(response);
    }

    private void handleResponseException(ImapProcessor.Responder responder, MailboxException e, HumanReadableText message, ImapSession session) {
        LOGGER.error("{}", message, e);
        // TODO: consider whether error message should be passed to the user
        final StatusResponse response = factory.untaggedNo(message);
        responder.respond(response);
    }

    protected void okComplete(ImapRequest request, ImapProcessor.Responder responder) {
        final StatusResponse response = factory.taggedOk(request.getTag(), request.getCommand(), HumanReadableText.COMPLETED);
        responder.respond(response);
    }

    protected void okComplete(ImapRequest request,  ResponseCode code, ImapProcessor.Responder responder) {
        final StatusResponse response = factory.taggedOk(request.getTag(), request.getCommand(), HumanReadableText.COMPLETED, code);
        responder.respond(response);
    }

    protected void no(ImapRequest request, ImapProcessor.Responder responder, HumanReadableText displayTextKey) {
        StatusResponse response = factory.taggedNo(request.getTag(), request.getCommand(), displayTextKey);
        responder.respond(response);
    }

    protected void no(ImapRequest request, ImapProcessor.Responder responder, HumanReadableText displayTextKey, StatusResponse.ResponseCode responseCode) {
        StatusResponse response = factory.taggedNo(request.getTag(), request.getCommand(), displayTextKey, responseCode);
        responder.respond(response);
    }

    protected void taggedBad(ImapRequest request, ImapProcessor.Responder responder, HumanReadableText e) {
        StatusResponse response = factory.taggedBad(request.getTag(), request.getCommand(), e);

        responder.respond(response);
    }

    protected void bye(ImapProcessor.Responder responder) {
        final StatusResponse response = factory.bye(HumanReadableText.BYE);
        responder.respond(response);
    }

    protected void bye(ImapProcessor.Responder responder, HumanReadableText key) {
        final StatusResponse response = factory.bye(key);
        responder.respond(response);
    }

    protected void processRequest(R request, ImapSession session, Responder responder) {
        processRequestReactive(request, session, responder).block();
    }

    protected Mono<Void> processRequestReactive(R request, ImapSession session, Responder responder) {
        return Mono.deferContextual(context -> Mono.fromRunnable(() -> {
            try (Closeable mdc = ReactorUtils.retrieveMDCBuilder(context).build()) {
                processRequest(request, session, responder);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        })).subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER)
            .then();
    }



    protected MailboxManager getMailboxManager() {
        return mailboxManager;
    }

    /**
     * See {@link InboxChildResolver#existingMailbox(MailboxPath, MailboxSession)}
     */
    protected Mono<MailboxPath> existingMailboxPath(MailboxPath requestedPath, ImapSession session) {
        return new InboxChildResolver(getMailboxManager()).existingMailbox(requestedPath, session.getMailboxSession());
    }

    /**
     * See {@link InboxChildResolver#newMailbox(MailboxPath, MailboxSession)}
     */
    protected Mono<MailboxPath> newMailboxPath(MailboxPath requestedPath, ImapSession session) {
        return new InboxChildResolver(getMailboxManager()).newMailbox(requestedPath, session.getMailboxSession());
    }

    protected StatusResponseFactory getStatusResponseFactory() {
        return factory;
    }

    /**
     * RFC 4314 section 4: the existence of a mailbox the user has no Lookup right on must not be revealed.
     * Answers like for a missing mailbox in that case, with an insufficient rights text otherwise.
     */
    protected Mono<Void> respondInsufficientRights(ImapRequest request, ImapProcessor.Responder responder, MailboxPath mailboxPath,
                                                   MailboxSession mailboxSession, Optional<ResponseCode> notFoundCode) {
        return Mono.from(getMailboxManager().myRightsReactive(mailboxPath, mailboxSession))
            .map(rights -> rights.contains(MailboxACL.Right.Lookup))
            .onErrorResume(MailboxException.class, e -> Mono.just(false))
            .defaultIfEmpty(false)
            .doOnNext(canLookup -> {
                if (canLookup) {
                    no(request, responder, HumanReadableText.UNSUFFICIENT_RIGHTS);
                } else {
                    notFoundCode.ifPresentOrElse(
                        code -> no(request, responder, HumanReadableText.FAILURE_NO_SUCH_MAILBOX, code),
                        () -> no(request, responder, HumanReadableText.FAILURE_NO_SUCH_MAILBOX));
                }
            })
            .then();
    }

    protected Mono<MessageManager> getSelectedMailboxReactive(ImapSession session, Mono<MessageManager> ifEmpty) {
        return Optional.ofNullable(session.getSelected())
            .map(selectedMailbox -> Mono.from(getMailboxManager()
                .getMailboxReactive(selectedMailbox.getMailboxId(), session.getMailboxSession())))
            .orElse(ifEmpty);
    }

    protected Mono<MessageManager> getSelectedMailboxReactive(ImapSession session) {
        return getSelectedMailboxReactive(session, Mono.error(() -> new MailboxException("Session not in SELECTED state")));
    }

    /**
     * A delegated session acts on behalf of another user (SASL authorization identity).
     */
    protected static boolean isDelegated(MailboxSession mailboxSession) {
        return mailboxSession.getLoggedInUser()
            .map(loggedInUser -> !loggedInUser.equals(mailboxSession.getUser()))
            .orElse(false);
    }

    /**
     * Like delegation settings, sharing is managed by the account owner only: a delegated session can not change the
     * rights of a mailbox. Extensions may allow some delegated sessions to.
     */
    protected boolean mayChangeRights(ImapSession session) {
        return !isDelegated(session.getMailboxSession());
    }

    protected static Optional<MailboxId> selectedMailboxId(ImapSession session) {
        return Optional.ofNullable(session.getSelected())
            .map(SelectedMailbox::getMailboxId);
    }

    /**
     * Return a {@link MessageRange} for the given values. If the MessageRange
     * can not be generated a {@link MailboxException} will get thrown
     */
    protected Optional<MessageRange> messageRange(SelectedMailbox selected, IdRange range, boolean useUids) throws MessageRangeException {
        long lowVal = range.getLowVal();
        long highVal = range.getHighVal();

        if (!useUids) {
            return Optional.of(msnRangeToMessageRange(selected, lowVal, highVal));
        } else {
            if (selected.existsCount() <= 0) {
                return Optional.empty();
            }
            // Take care of "*" and "*:*" values by return the last message in
            // the mailbox. See IMAP-289
            MessageUid lastUid = selected.getLastUid().orElse(MessageUid.MIN_VALUE);
            if (lowVal == Long.MAX_VALUE && highVal == Long.MAX_VALUE) {
                return Optional.of(MessageRange.one(lastUid));
            } else if (highVal == Long.MAX_VALUE && lastUid.compareTo(MessageUid.of(lowVal)) < 0) {
                // Sequence uid ranges which use *:<uid-higher-then-last-uid>
                // MUST return at least the highest uid in the mailbox
                // See IMAP-291
                return Optional.of(MessageRange.one(lastUid));
            } 
            return Optional.of(MessageRange.range(MessageUid.of(lowVal), MessageUid.of(highVal)));
        }
    }

    private MessageRange msnRangeToMessageRange(SelectedMailbox selected, long lowVal, long highVal)
            throws MessageRangeException {
        if (lowVal == Long.MAX_VALUE && highVal == Long.MAX_VALUE) {
            // Take care of "*" and "*:*" values by returning the last message in the mailbox. See IMAP-289
            return selected.getLastUid().map(MessageRange::one).orElseGet(MessageRange::all);
        } else if (lowVal == 1 && highVal == Long.MAX_VALUE) {
            // Take care of "1:*" values by returning all messages in the mailbox. See IMAP-289
            return MessageRange.all();
        }

        MessageUid lowUid = msnlowValToUid(selected, lowVal);
        MessageUid highUid = msnHighValToUid(selected, highVal);
        return MessageRange.range(lowUid, highUid);
    }

    private MessageUid msnlowValToUid(SelectedMailbox selected, long lowVal) throws MessageRangeException {
        Optional<MessageUid> uid;
        if (lowVal != Long.MIN_VALUE) {
            uid = selected.uid((int) lowVal);
            if (!uid.isPresent()) {
                throw new MessageRangeException("No message found with msn " + lowVal);
            }
        } else {
            uid = selected.getFirstUid();
            if (!uid.isPresent()) {
                throw new MessageRangeException("Mailbox is empty");
            }
        }
        return uid.get();
    }
    

    private MessageUid msnHighValToUid(SelectedMailbox selected, long highVal) throws MessageRangeException {
        Optional<MessageUid> uid;
        if (highVal != Long.MAX_VALUE) {
            uid = selected.uid((int) highVal);
            if (!uid.isPresent()) {
                throw new MessageRangeException("No message found with msn " + highVal);
            }
        } else {
            uid = selected.getLastUid();
            if (!uid.isPresent()) {
                throw new MessageRangeException("Mailbox is empty");
            }
        }
        return uid.get();
    }
    
    /**
     * Format MessageRange to RANGE format applying selected folder min & max
     * UIDs constraints
     * 
     * @param selected
     *            currently selected mailbox
     * @param range
     *            input range
     * @return normalized message range, empty when no message of the selected folder can match it
     */
    protected Optional<MessageRange> normalizeMessageRange(SelectedMailbox selected, MessageRange range) {
        Type rangeType = range.getType();
        MessageUid start;
        MessageUid end;

        switch (rangeType) {
        case ONE:
            return Optional.of(range);
        case ALL:
            start = selected.getFirstUid().orElse(MessageUid.MIN_VALUE);
            end = selected.getLastUid().orElse(MessageUid.MAX_VALUE);
            return Optional.of(MessageRange.range(start, end));
        case RANGE:
            start = range.getUidFrom();
            if (start.equals(MessageUid.MAX_VALUE) || start.compareTo(selected.getFirstUid().orElse(MessageUid.MIN_VALUE)) < 0) {
                start = selected.getFirstUid().orElse(MessageUid.MIN_VALUE);
            }
            end = range.getUidTo();
            if (end.equals(MessageUid.MAX_VALUE) || end.compareTo(selected.getLastUid().orElse(MessageUid.MAX_VALUE)) > 0) {
                end = selected.getLastUid().orElse(MessageUid.MAX_VALUE);
            }
            return normalizedRange(start, end);
        case FROM:
            start = range.getUidFrom();
            if (start.equals(MessageUid.MAX_VALUE) || start.compareTo(selected.getFirstUid().orElse(MessageUid.MIN_VALUE)) < 0) {
                start = selected.getFirstUid().orElse(MessageUid.MIN_VALUE);
            }
            
            end = selected.getLastUid().orElse(MessageUid.MAX_VALUE);
            return normalizedRange(start, end);
        default:
            throw new RuntimeException("Unknown message range type: " + rangeType);
        }
    }

    private Optional<MessageRange> normalizedRange(MessageUid start, MessageUid end) {
        if (start.compareTo(end) > 0) {
            // MessageRange.range would turn an inverted range into an open ended one
            return Optional.empty();
        }
        return Optional.of(MessageRange.range(start, end));
    }
    
    /**
     * Send VANISHED responses if needed.
     *
     * UIDNEXT is read from the store, while the UIDs of the selected mailbox are the ones this session knows of: messages
     * added but whose event did not reach this session yet are below UIDNEXT without being known by the session. They are
     * read from the store so that they are not reported as expunged.
     *
     * @param requestedRanges UID ranges supplied by the client, not restricted to the UIDs of the selected mailbox:
     *                        expunged UIDs lower than the first remaining UID or higher than the last one must be reported.
     * @param uidNext UIDNEXT of the selected mailbox: UIDs greater or equal were never assigned, thus never expunged. It
     *                must be read before calling this method.
     */
    protected Mono<Void> respondVanished(SelectedMailbox selectedMailbox, List<MessageRange> requestedRanges, MessageUid uidNext,
                                         MessageManager mailbox, MailboxSession mailboxSession, Responder responder) {
        MessageUid firstUidUnknownBySession = selectedMailbox.getLastUid()
            .map(MessageUid::next)
            .orElse(MessageUid.MIN_VALUE);
        if (firstUidUnknownBySession.compareTo(uidNext) >= 0) {
            return Mono.fromRunnable(() -> respondVanished(selectedMailbox, requestedRanges, uidNext, ImmutableSet.of(), responder));
        }
        return Flux.from(mailbox.listMessagesMetadata(MessageRange.range(firstUidUnknownBySession, uidNext.previous()), mailboxSession))
            .map(metaData -> metaData.getComposedMessageId().getUid())
            .collect(ImmutableSet.toImmutableSet())
            .doOnNext(storedUidsUnknownBySession -> respondVanished(selectedMailbox, requestedRanges, uidNext, storedUidsUnknownBySession, responder))
            .then();
    }

    private void respondVanished(SelectedMailbox selectedMailbox, List<MessageRange> requestedRanges, MessageUid uidNext,
                                 Set<MessageUid> storedUidsUnknownBySession, Responder responder) {
        // Work on ranges so that the cost depends on the mailbox content and not on the span of the requested UIDs.
        // Closed-open ranges keep the range set canonical over the discrete UID domain.
        RangeSet<Long> vanishedUids = TreeRangeSet.create();
        requestedRanges.stream()
            .flatMap(range -> vanishedCandidates(range, uidNext).stream())
            .forEach(vanishedUids::add);
        if (vanishedUids.isEmpty()) {
            return;
        }
        Stream.concat(selectedMailbox.allUids().stream(), storedUidsUnknownBySession.stream())
            .forEach(uid -> vanishedUids.remove(Range.closedOpen(uid.asLong(), uid.asLong() + 1)));

        UidRange[] vanishedIdRanges = vanishedUids.asRanges()
            .stream()
            .map(range -> new UidRange(MessageUid.of(range.lowerEndpoint()), MessageUid.of(range.upperEndpoint() - 1)))
            .toArray(UidRange[]::new);
        if (vanishedIdRanges.length > 0) {
            responder.respond(new VanishedResponse(vanishedIdRanges, true));
        }
    }

    private Optional<Range<Long>> vanishedCandidates(MessageRange range, MessageUid uidNext) {
        long lowerBound = range.getUidFrom().asLong();
        long upperBound = Math.min(range.getUidTo().asLong(), uidNext.asLong() - 1);
        if (lowerBound > upperBound) {
            return Optional.empty();
        }
        return Optional.of(Range.closedOpen(lowerBound, upperBound + 1));
    }

    protected UidRange[] uidRanges(Collection<MessageRange> mRanges) {
        UidRange[] idRanges = new UidRange[mRanges.size()];
        Iterator<MessageRange> mIt = mRanges.iterator();
        int i = 0;
        while (mIt.hasNext()) {
            MessageRange mr = mIt.next();
            UidRange ir;
            if (mr.getType() == Type.ONE) {
                ir = new UidRange(mr.getUidFrom());
            } else {
                ir = new UidRange(mr.getUidFrom(), mr.getUidTo());
            }
            idRanges[i++] = ir;
        }
        return idRanges;
    }

}
