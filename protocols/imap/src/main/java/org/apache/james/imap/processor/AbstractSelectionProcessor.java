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

import static org.apache.james.mailbox.MessageManager.MailboxMetaData.RecentMode.IGNORE;
import static org.apache.james.mailbox.MessageManager.MailboxMetaData.RecentMode.RESET;
import static org.apache.james.mailbox.MessageManager.MailboxMetaData.RecentMode.RETRIEVE;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import jakarta.mail.Flags;

import org.apache.james.events.EventBus;
import org.apache.james.imap.api.ImapConfiguration;
import org.apache.james.imap.api.ImapConstants;
import org.apache.james.imap.api.ImapMessage;
import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.message.Capability;
import org.apache.james.imap.api.message.IdRange;
import org.apache.james.imap.api.message.UidRange;
import org.apache.james.imap.api.message.request.ImapRequest;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.message.response.StatusResponse.ResponseCode;
import org.apache.james.imap.api.message.response.StatusResponseFactory;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.api.process.SearchResUtil;
import org.apache.james.imap.api.process.SelectedMailbox;
import org.apache.james.imap.main.PathConverter;
import org.apache.james.imap.message.request.AbstractMailboxSelectionRequest;
import org.apache.james.imap.message.request.AbstractMailboxSelectionRequest.ClientSpecifiedUidValidity;
import org.apache.james.imap.message.response.ExistsResponse;
import org.apache.james.imap.message.response.FetchResponse;
import org.apache.james.imap.message.response.RecentResponse;
import org.apache.james.imap.processor.base.SelectedMailboxImpl;
import org.apache.james.mailbox.MailboxCounterCorrector;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageManager.MailboxMetaData;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.ModSeq;
import org.apache.james.mailbox.exception.InsufficientRightsException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.UidValidity;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.util.ReactorUtils;
import org.apache.james.util.lambdas.Throwing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterators;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

abstract class AbstractSelectionProcessor<R extends AbstractMailboxSelectionRequest> extends AbstractMailboxProcessor<R> implements PermitEnableCapabilityProcessor {
    private static final Logger LOGGER = LoggerFactory.getLogger(AbstractSelectionProcessor.class);
    private static final List<Capability> CAPS = ImmutableList.of(ImapConstants.SUPPORTS_QRESYNC, ImapConstants.SUPPORTS_CONDSTORE);

    private final StatusResponseFactory statusResponseFactory;

    private final PathConverter.Factory pathConverterFactory;
    private final boolean openReadOnly;
    private final EventBus eventBus;
    private final MailboxCounterCorrector mailboxCounterCorrector;
    private Duration selectedMailboxCacheTtl = ImapConfiguration.DEFAULT_SELECTED_MAILBOX_CACHE_TTL;

    public AbstractSelectionProcessor(Class<R> acceptableClass, MailboxManager mailboxManager, StatusResponseFactory statusResponseFactory, PathConverter.Factory pathConverterFactory, boolean openReadOnly,
                                      MetricFactory metricFactory, EventBus eventBus, MailboxCounterCorrector mailboxCounterCorrector) {
        super(acceptableClass, mailboxManager, statusResponseFactory, metricFactory);
        this.statusResponseFactory = statusResponseFactory;
        this.pathConverterFactory = pathConverterFactory;
        this.openReadOnly = openReadOnly;

        this.eventBus = eventBus;
        this.mailboxCounterCorrector = mailboxCounterCorrector;
    }

    @Override
    public void configure(ImapConfiguration imapConfiguration) {
        super.configure(imapConfiguration);
        this.selectedMailboxCacheTtl = imapConfiguration.getSelectedMailboxCacheTtl();
    }

    @Override
    protected Mono<Void> processRequestReactive(R request, ImapSession session, Responder responder) {
        MailboxPath requestedPath = pathConverterFactory.forSession(session).buildFullPath(request.getMailboxName());
        return existingMailboxPath(requestedPath, session)
            .flatMap(fullMailboxPath -> processRequestReactive(request, session, responder, fullMailboxPath));
    }

    private Mono<Void> processRequestReactive(R request, ImapSession session, Responder responder, MailboxPath fullMailboxPath) {
        String mailboxName = request.getMailboxName();
        return respond(session, fullMailboxPath, request, responder)
            .onErrorResume(MailboxNotFoundException.class, e -> {
                responder.respond(statusResponseFactory.taggedNo(request.getTag(), request.getCommand(), HumanReadableText.FAILURE_NO_SUCH_MAILBOX));
                return ReactorUtils.logAsMono(() -> LOGGER.debug("Select failed as mailbox does not exist {}", mailboxName, e));
            })
            .onErrorResume(MailboxException.class, e -> {
                no(request, responder, HumanReadableText.FAILED);
                return ReactorUtils.logAsMono(() -> LOGGER.error("Select failed for mailbox {}", mailboxName, e));
            });
    }

    private Mono<Void> respond(ImapSession session, MailboxPath fullMailboxPath, AbstractMailboxSelectionRequest request, Responder responder) {
        ClientSpecifiedUidValidity lastKnownUidValidity = request.getLastKnownUidValidity();
        IdRange[] knownSequences = request.getKnownSequenceSet();
        UidRange[] knownUids = request.getKnownUidSet();

        // Check if a QRESYNC parameter was used and if so if QRESYNC was enabled before.
        // If it was not enabled before its needed to return a BAD response
        //
        // From RFC5162 3.1. QRESYNC Parameter to SELECT/EXAMINE
        //
        //    A server MUST respond with a tagged BAD response if the Quick
        //    Resynchronization parameter to SELECT/EXAMINE command is specified
        //    and the client hasn't issued "ENABLE QRESYNC" in the current
        //    connection.
        if (!lastKnownUidValidity.isUnknown() && !EnableProcessor.getEnabledCapabilities(session).contains(ImapConstants.SUPPORTS_QRESYNC)) {
            taggedBad(request, responder, HumanReadableText.QRESYNC_NOT_ENABLED);
            return Mono.empty();
        }

        return selectMailbox(fullMailboxPath, session, responder)
            .doOnNext(metaData -> {
                    SelectedMailbox selected = session.getSelected();

                    mailboxId(responder, selected.getMailboxId());
                    flags(responder, selected);
                    exists(responder, metaData, selected);
                    recent(responder, selected);
                    uidValidity(responder, metaData);
                })
            .flatMap(metadata -> firstUnseen(session, fullMailboxPath, responder, metadata.getFirstUnseen(), session.getSelected())
            .thenReturn(metadata))
            .flatMap(metaData -> session.getSelected().messageManager()
                .doOnNext(messageManager -> permanentFlags(responder, metaData.getPermanentFlags(), session.getSelected(), messageManager, session.getMailboxSession()))
                .thenReturn(metaData))
            .flatMap(metaData -> {
                SelectedMailbox selected = session.getSelected();
                selected.resetNewApplicableFlags();
                highestModSeq(responder, metaData);
                uidNext(responder, metaData, selected);

                if (request.getCondstore()) {
                    condstoreEnablingCommand(session, responder, metaData, false);
                }

                // Now do the QRESYNC processing if necessary
                //
                // If the mailbox does not store the mod-sequence in a permanent way its needed to not process the QRESYNC parameters
                // The same is true if none are given ;)
                if (!lastKnownUidValidity.isUnknown()) {
                    if (lastKnownUidValidity.correspondsTo(metaData.getUidValidity())) {

                        //  If the provided UIDVALIDITY matches that of the selected mailbox, the
                        //  server then checks the last known modification sequence.
                        //
                        //  The server sends the client any pending flag changes (using FETCH
                        //  responses that MUST contain UIDs) and expunges those that have
                        //  occurred in this mailbox since the provided modification sequence.

                        Mono<Void> vanishedResponses = uidSet(request, metaData)
                            .map(uidSet -> vanishedRanges(knownSequences, knownUids, selected, uidSet))
                            .map(ranges -> selected.messageManager()
                                .flatMap(mailbox -> respondVanished(selected, ranges, metaData.getUidNext(), mailbox, session.getMailboxSession(), responder)))
                            .orElse(Mono.empty());

                        Mono<Void> changedFlagsResponses = uidSet(request, metaData)
                            .map(uidSet -> selected.messageManager()
                                .flatMap(mailbox -> respondChangedFlags(selected, uidSet, request.getKnownModSeq(), mailbox, session.getMailboxSession(), responder)))
                            .orElse(Mono.empty());

                        return vanishedResponses
                            .then(changedFlagsResponses)
                            .then(Mono.fromRunnable(() -> {
                                taggedOk(responder, request, metaData, HumanReadableText.SELECT);
                                resetSavedSequenceSet(session);
                            }));
                    } else {

                        taggedOk(responder, request, metaData, HumanReadableText.QRESYNC_UIDVALIDITY_MISMATCH);
                    }
                } else {
                    taggedOk(responder, request, metaData, HumanReadableText.SELECT);
                }

                resetSavedSequenceSet(session);
                return Mono.<Void>empty();
            })
            .then();
    }

    /**
     * RFC 7162 section 3.2.5.1: FETCH responses, with UIDs, for the messages whose flags changed since the
     * mod-sequence known by the client.
     */
    private Mono<Void> respondChangedFlags(SelectedMailbox selected, UidRange[] uidSet, long knownModSeq,
                                           MessageManager mailbox, MailboxSession mailboxSession, Responder responder) {
        return Flux.fromArray(uidSet)
            .map(UidRange::toMessageRange)
            .concatMap(range -> Flux.from(mailbox.listMessagesMetadata(range, mailboxSession)))
            .filter(metaData -> metaData.getModSeq().asLong() > knownModSeq)
            .doOnNext(metaData -> {
                MessageUid uid = metaData.getComposedMessageId().getUid();
                selected.msn(uid).foldSilent(() -> null, msn -> {
                    Flags flags = metaData.getFlags();
                    if (selected.isRecent(uid)) {
                        flags.add(Flags.Flag.RECENT);
                    } else {
                        flags.remove(Flags.Flag.RECENT);
                    }
                    responder.respond(new FetchResponse(msn, flags, uid, null, metaData.getModSeq(), null, null, null, null, null, null, null, null));
                    return null;
                });
            })
            .then();
    }

    private Mono<MessageUid> firstUnseen(ImapSession session, MailboxPath fullMailboxPath, Responder responder, MessageUid firstUnseen, SelectedMailbox selected) {
        // try to write the UNSEEN message to the client and retry if we fail because of concurrent sessions.
        // See IMAP-345

        if (firstUnseen == null) {
            return Mono.empty();
        }

        return Flux.<MessageUid>concat(
            Flux.just(firstUnseen),
            Flux.range(0, 5)
                .concatMap(i -> retrieveFirstUnseen(session, fullMailboxPath, responder)))
            .filter(unseenUid -> unseen(responder, firstUnseen, selected))
            .next()
            .switchIfEmpty(Mono.fromCallable(() -> {
                // if we not was able to get find the unseen within 5 retries we should just not send it
                LOGGER.info("Unable to uid for unseen message {} in mailbox {}", firstUnseen, selected.getMailboxId().serialize());
                return firstUnseen;
            }));
    }

    private Mono<MessageUid> retrieveFirstUnseen(ImapSession session, MailboxPath fullMailboxPath, Responder responder) {
        return selectMailbox(fullMailboxPath, session, responder)
            .map(MailboxMetaData::getFirstUnseen);
    }

    private Optional<UidRange[]> uidSet(AbstractMailboxSelectionRequest request, MailboxMetaData metaData) {
        return Optional.ofNullable(request.getUidSet())
            .or(() -> {
                // See mailbox had some messages stored before, if not we don't need to query at all
                MessageUid uidNext = metaData.getUidNext();
                if (!uidNext.isFirst()) {
                    // Use UIDNEXT -1 as max uid as stated in the QRESYNC RFC
                    return Optional.of(new UidRange[] {new UidRange(MessageUid.MIN_VALUE, uidNext.previous())});
                }
                return Optional.empty();
            });
    }

    private void resetSavedSequenceSet(ImapSession session) {
        // Reset the saved sequence-set after successful SELECT / EXAMINE
        // See RFC 5812 2.1. Normative Description of the SEARCHRES Extension
        SearchResUtil.resetSavedSequenceSet(session);
    }

    private List<MessageRange> vanishedRanges(IdRange[] knownSequences, UidRange[] knownUids, SelectedMailbox selected, UidRange[] uidSet) {
        // RFC5162 3.1. QRESYNC Parameter to SELECT/EXAMINE
        //
        // Message sequence match data:
        //
        //      A client MAY provide a parenthesized list of a message sequence set
        //      and the corresponding UID sets.  Both MUST be provided in ascending
        //      order.  The server uses this data to restrict the range for which it
        //      provides expunged message information.
        //
        //
        //      Conceptually, the client provides a small sample of sequence numbers
        //      for which it knows the corresponding UIDs.  The server then compares
        //      each sequence number and UID pair the client provides with the
        //      current state of the mailbox.  If a pair matches, then the client
        //      knows of any expunges up to, and including, the message, and thus
        //      will not include that range in the VANISHED response, even if the
        //      "mod-sequence-value" provided by the client is too old for the server
        //      to have data of when those messages were expunged.
        //
        //      Thus, if the Nth message number in the first set in the list is 4,
        //      and the Nth UID in the second set in the list is 8, and the mailbox's
        //      fourth message has UID 8, then no UIDs equal to or less than 8 are
        //      present in the VANISHED response.  If the (N+1)th message number is
        //      12, and the (N+1)th UID is 24, and the (N+1)th message in the mailbox
        //      has UID 25, then the lowest UID included in the VANISHED response
        //      would be 9.
        if (knownSequences != null && knownUids != null) {

            uidSet = recomputeUidSet(knownSequences, knownUids, selected, uidSet);

        }

        List<MessageRange> ranges = new ArrayList<>();
        for (UidRange range : uidSet) {
            MessageRange messageSet = range.toMessageRange();
            if (messageSet != null) {
                ranges.add(messageSet);
            }
        }

        //      As we don't store the <<MSN, UID>, <MODSEQ>> in a permanent way its the best to just ignore it here.
        //
        //      From RFC5162 4.1. Server Implementations That Don't Store Extra State
        //
        //
        //          Strictly speaking, a server implementation that doesn't remember mod-
        //          sequences associated with expunged messages can be considered
        //          compliant with this specification.  Such implementations return all
        //          expunged messages specified in the UID set of the UID FETCH
        //          (VANISHED) command every time, without paying attention to the
        //          specified CHANGEDSINCE mod-sequence.  Such implementations are
        //          discouraged, as they can end up returning VANISHED responses that are
        //          bigger than the result of a UID SEARCH command for the same UID set.
        //
        //          Clients that use the message sequence match data can reduce the scope
        //          of this VANISHED response substantially in the typical case where
        //          expunges have not happened, or happen only toward the end of the
        //          mailbox.
        //
        return ranges;
    }

    /**
     * RFC 7162 section 3.2.5.2: the message sequence match data is evaluated pair by pair, the Nth message number
     * against the Nth UID, once both sets are expanded. The UIDs up to the last matching pair before the first one that
     * fails need not be reported as vanished.
     */
    @VisibleForTesting
    UidRange[] recomputeUidSet(IdRange[] knownSequences, UidRange[] knownUids, SelectedMailbox selected, UidRange[] uidSet) {
        long sequenceCount = Arrays.stream(knownSequences)
            .mapToLong(range -> range.getHighVal() - range.getLowVal() + 1)
            .sum();
        long uidCount = Arrays.stream(knownUids)
            .mapToLong(range -> range.getHighVal().asLong() - range.getLowVal().asLong() + 1)
            .sum();
        if (sequenceCount != uidCount) {
            // The match data is inconsistent: ignore it, and report every expunged UID
            return uidSet;
        }

        Iterator<Long> sequences = Iterators.concat(Iterators.transform(Iterators.forArray(knownSequences), IdRange::iterator));
        Iterator<MessageUid> uids = Iterators.concat(Iterators.transform(Iterators.forArray(knownUids), UidRange::iterator));
        MessageUid lastMatchingUid = MessageUid.MIN_VALUE;
        while (sequences.hasNext() && uids.hasNext()) {
            long sequence = sequences.next();
            MessageUid uid = uids.next();
            boolean matches = sequence <= Integer.MAX_VALUE
                && selected.uid((int) sequence).filter(uid::equals).isPresent();
            if (!matches) {
                break;
            }
            lastMatchingUid = uid;
        }

        return filter(uidSet, lastMatchingUid);
    }

    private UidRange[] filter(UidRange[] uidSet, MessageUid lowerBound) {
        return Arrays.stream(uidSet)
            .flatMap(range -> filter(range, lowerBound))
            .toArray(UidRange[]::new);
    }

    private Stream<UidRange> filter(UidRange range, MessageUid lowerBound) {
        if (range.getLowVal().compareTo(lowerBound) < 0) {
            if (range.getHighVal().compareTo(lowerBound) > 0) {
                return Stream.of(new UidRange(lowerBound, range.getHighVal()));
            } else {
                return Stream.empty();
            }
        } else {
            return Stream.of(range);
        }
    }

    private void highestModSeq(Responder responder, MailboxMetaData metaData) {
        ModSeq highestModSeq = metaData.getHighestModSeq();
        StatusResponse untaggedOk = statusResponseFactory.untaggedOk(HumanReadableText.HIGHEST_MOD_SEQ, ResponseCode.highestModSeq(highestModSeq));
        responder.respond(untaggedOk);        
    }

    private void uidNext(Responder responder, MailboxMetaData metaData, SelectedMailbox selected) {
        // RFC 9051 section 2.3.1.1: UIDNEXT is greater than the UID of every message announced. The metadata is read
        // after the selected messages: a message delivered meanwhile can be known by one and not by the other.
        final MessageUid uid = selected.getLastUid()
            .map(MessageUid::next)
            .filter(nextOfLastKnown -> nextOfLastKnown.compareTo(metaData.getUidNext()) > 0)
            .orElse(metaData.getUidNext());
        final StatusResponse untaggedOk = statusResponseFactory.untaggedOk(HumanReadableText.UIDNEXT, ResponseCode.uidNext(uid));
        responder.respond(untaggedOk);
    }

    private void taggedOk(Responder responder, ImapRequest request, MailboxMetaData metaData, HumanReadableText text) {
        final boolean writeable = metaData.isWriteable() && !openReadOnly;
        final ResponseCode code;
        if (writeable) {
            code = ResponseCode.readWrite();
        } else {
            code = ResponseCode.readOnly();
        }
        final StatusResponse taggedOk = statusResponseFactory.taggedOk(request.getTag(), request.getCommand(), text, code);
        responder.respond(taggedOk);
    }

    private boolean unseen(Responder responder, MessageUid firstUnseen, SelectedMailbox selected) {
        if (firstUnseen != null) {
            final MessageUid unseenUid = firstUnseen;

            return selected.msn(unseenUid).foldSilent(() -> {
                LOGGER.debug("No message found with uid {} in mailbox {}", unseenUid, selected.getMailboxId().serialize());
                return false;
            }, msn -> {
                final StatusResponse untaggedOk = statusResponseFactory.untaggedOk(HumanReadableText.unseen(msn), ResponseCode.unseen(msn));
                responder.respond(untaggedOk);
                return true;
            });
        }
        return true;
    }

    private void uidValidity(Responder responder, MailboxMetaData metaData) {
        final UidValidity uidValidity = metaData.getUidValidity();
        final StatusResponse untaggedOk = statusResponseFactory.untaggedOk(HumanReadableText.UID_VALIDITY, ResponseCode.uidValidity(uidValidity));
        responder.respond(untaggedOk);
    }

    private void recent(Responder responder, SelectedMailbox selected) {
        final int recentCount = selected.recentCount();
        final RecentResponse recentResponse = new RecentResponse(recentCount);
        responder.respond(recentResponse);
    }

    private void exists(Responder responder, MailboxMetaData metaData, SelectedMailbox selectedMailbox) {
        long messageCount = metaData.getMessageCount();
        long realMessageCount = selectedMailbox.existsCount();

        responder.respond(new ExistsResponse(realMessageCount));

        if (messageCount != realMessageCount) {
            LOGGER.warn("Invalid counter for {}, was {} and should have been {}", selectedMailbox.getMailboxId().serialize(),
                messageCount, realMessageCount);
            selectedMailbox.messageManager()
                .flatMap(mailboxCounterCorrector::fixCountersFor)
                .subscribeOn(Schedulers.parallel())
                .subscribe();
        }
    }

    private void mailboxId(Responder responder, MailboxId mailboxId) {
        StatusResponse untaggedOk = statusResponseFactory.untaggedOk(HumanReadableText.OK, ResponseCode.mailboxId(mailboxId));
        responder.respond(untaggedOk);
    }

    private Mono<MailboxMetaData> selectMailbox(MailboxPath mailboxPath, ImapSession session, Responder responder) {
        final MailboxManager mailboxManager = getMailboxManager();
        final MailboxSession mailboxSession = session.getMailboxSession();
        final SelectedMailbox currentMailbox = session.getSelected();

        return Mono.from(mailboxManager.getMailboxReactive(mailboxPath, mailboxSession))
            .<MessageManager>handle(Throwing.biConsumer((mailbox, sink) -> {
                if (mailboxManager.hasRight(mailbox.getMailboxEntity(), MailboxACL.Right.Read, mailboxSession)) {
                    sink.next(mailbox);
                } else {
                    sink.error(new InsufficientRightsException("'r' right is needed to select a mailbox"));
                }
            }))
            .flatMap(Throwing.function(mailbox -> selectMailbox(session, responder, mailbox, currentMailbox)
                .doOnNext(sessionMailbox -> sessionMailbox.setReadOnly(openReadOnly))
                .flatMap(Throwing.function(sessionMailbox ->
                    mailbox.getMetaDataReactive(recentMode(!openReadOnly, mailbox, mailboxSession), mailboxSession, EnumSet.of(MailboxMetaData.Item.FirstUnseen, MailboxMetaData.Item.HighestModSeq, MailboxMetaData.Item.NextUid, MailboxMetaData.Item.MailboxCounters))
                        .doOnNext(next -> addRecent(next, sessionMailbox))))));
    }

    private MailboxMetaData.RecentMode recentMode(boolean reset, MessageManager mailbox, MailboxSession session) {
        if (reset) {
            try {
                if (getMailboxManager().myRights(mailbox.getMailboxEntity(), session).contains(MailboxACL.Right.Write)) {
                    return RESET;
                }
                // https://datatracker.ietf.org/doc/html/rfc3501#section-6.3.1
                //      If the client is not permitted to modify the mailbox but is
                //      permitted read access, the mailbox is selected as read-only, and
                //      the server MUST prefix the text of the tagged OK response to
                //      SELECT with the "[READ-ONLY]" response code.
                return RETRIEVE;
            } catch (MailboxException e) {
                return RESET;
            }
        }
        return RETRIEVE;
    }

    private Mono<SelectedMailbox> selectMailbox(ImapSession session, Responder responder, MessageManager mailbox, SelectedMailbox currentMailbox) throws MailboxException {
        if (currentMailbox == null || !currentMailbox.getMailboxId().equals(mailbox.getId())) {
            // QRESYNC EXTENSION
            //
            // Response with the CLOSE return-code when the currently selected mailbox is closed implicitly using the SELECT/EXAMINE command on another mailbox
            //
            // See rfc5162 3.7. CLOSED Response Code
            if (currentMailbox != null && EnableProcessor.getEnabledCapabilities(session).contains(ImapConstants.SUPPORTS_QRESYNC)) {
                responder.respond(getStatusResponseFactory()
                    .untaggedOk(HumanReadableText.QRESYNC_CLOSED, ResponseCode.closed()));
            }
            SelectedMailboxImpl selectedMailbox = new SelectedMailboxImpl(getMailboxManager(), eventBus, session.getMailboxSession(), mailbox,
                selectedMailboxCacheTtl, Clock.systemUTC());

            return session.selected(selectedMailbox)
                .then(selectedMailbox.finishInit())
                .thenReturn(selectedMailbox);
        } else {
            return Mono.just(currentMailbox);
        }
    }

    private void addRecent(MailboxMetaData metaData, SelectedMailbox sessionMailbox) {
        final List<MessageUid> recentUids = metaData.getRecent();
        for (MessageUid uid : recentUids) {
            sessionMailbox.addRecent(uid);
        }
    }

    @Override
    public List<Capability> getImplementedCapabilities(ImapSession session) {
        return CAPS;
    }

    @Override
    public List<Capability> getPermitEnableCapabilities(ImapSession session) {
        return CAPS;
    }

    @Override
    public Mono<Void> enable(ImapMessage message, Responder responder, ImapSession session, Capability capability) {
        if (EnableProcessor.getEnabledCapabilities(session).contains(capability) == false) {
            SelectedMailbox sm = session.getSelected();
            // Send a HIGHESTMODSEQ response if the there was a select mailbox before and the client just enabled
            // QRESYNC or CONDSTORE
            //
            // See http://www.dovecot.org/list/dovecot/2008-March/029561.html
            if (capability.equals(ImapConstants.SUPPORTS_CONDSTORE) || capability.equals(ImapConstants.SUPPORTS_QRESYNC)) {
                if (sm != null) {
                    boolean send = true;
                    return getSelectedMailboxReactive(session,
                            Mono.error(() -> new EnableException("Unable to enable " + capability.asString(), new MailboxException("Session not in SELECTED state"))))
                        .flatMap(Throwing.function(mailbox -> mailbox.getMetaDataReactive(IGNORE, session.getMailboxSession(), EnumSet.of(MailboxMetaData.Item.HighestModSeq))))
                        .doOnNext(metaData -> condstoreEnablingCommand(session, responder, metaData, send))
                        .then();
                }
                boolean send = false;
                MailboxMetaData metaData  = null;
                return Mono.fromRunnable(() -> condstoreEnablingCommand(session, responder, metaData, send));
            }
        }
        return Mono.empty();
    }
    
    
}
