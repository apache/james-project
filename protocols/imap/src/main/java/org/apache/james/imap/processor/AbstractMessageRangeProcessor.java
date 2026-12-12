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

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.james.core.Username;
import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.message.IdRange;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.message.response.StatusResponseFactory;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.api.process.SelectedMailbox;
import org.apache.james.imap.main.PathConverter;
import org.apache.james.imap.message.request.AbstractMessageRangeRequest;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.MessageRangeException;
import org.apache.james.mailbox.exception.OverQuotaException;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.model.UidValidity;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.util.AuditTrail;
import org.apache.james.util.ReactorUtils;
import org.apache.james.util.lambdas.Throwing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public abstract class AbstractMessageRangeProcessor<R extends AbstractMessageRangeRequest> extends AbstractMailboxProcessor<R> {
    private static final Logger LOGGER = LoggerFactory.getLogger(AbstractMessageRangeProcessor.class);

    private final PathConverter.Factory pathConverterFactory;

    public AbstractMessageRangeProcessor(Class<R> acceptableClass, MailboxManager mailboxManager, StatusResponseFactory factory,
                                         MetricFactory metricFactory, PathConverter.Factory pathConverterFactory) {
        super(acceptableClass, mailboxManager, factory, metricFactory);
        this.pathConverterFactory = pathConverterFactory;
    }

    protected abstract Flux<MessageRange> process(MailboxId targetMailbox,
                                                  SelectedMailbox currentMailbox,
                                                  MailboxSession mailboxSession,
                                                  MessageRange messageSet);

    protected Flux<MessageRange> processAll(MailboxId targetMailbox,
                                            SelectedMailbox currentMailbox,
                                            MailboxSession mailboxSession,
                                            List<MessageRange> messageSets) {
        return Flux.fromIterable(messageSets)
            .concatMap(set -> process(targetMailbox, currentMailbox, mailboxSession, set));
    }

    protected abstract String getOperationName();

    @Override
    protected Mono<Void> processRequestReactive(R request, ImapSession session, Responder responder) {
        MailboxPath requestedPath = pathConverterFactory.forSession(session).buildFullPath(request.getMailboxName());
        return existingMailboxPath(requestedPath, session)
            .flatMap(targetMailbox -> processRequestReactive(request, session, responder, targetMailbox));
    }

    private Mono<Void> processRequestReactive(R request, ImapSession session, Responder responder, MailboxPath targetMailbox) {
        MailboxSession mailboxSession = session.getMailboxSession();

        return Mono.from(getMailboxManager().mailboxExists(targetMailbox, mailboxSession))
            .flatMap(targetExists -> {
                if (!targetExists) {
                    no(request, responder, HumanReadableText.FAILURE_NO_SUCH_MAILBOX, StatusResponse.ResponseCode.tryCreate());
                    return Mono.empty();
                } else {
                    return handleRanges(request, session, targetMailbox, mailboxSession)
                        .flatMap(code -> respondCompletion(request, session, responder, code));
                }
            })
            .onErrorResume(MailboxNotFoundException.class, e -> {
                // The target exists but the user has no Lookup right on it: do not reveal its existence (RFC 4314 section 4)
                no(request, responder, HumanReadableText.FAILURE_NO_SUCH_MAILBOX, StatusResponse.ResponseCode.tryCreate());
                return ReactorUtils.logAsMono(() -> LOGGER.info("{} failed from mailbox {} to {}: {}",
                    getOperationName(), selectedMailboxId(session), targetMailbox, e.getMessage()));
            })
            .onErrorResume(MessageRangeException.class, e -> {
                taggedBad(request, responder, HumanReadableText.INVALID_MESSAGESET);
                return ReactorUtils.logAsMono(() -> LOGGER.debug("{} failed from mailbox {} to {} for invalid sequence-set {}",
                    getOperationName(), selectedMailboxId(session), targetMailbox, request.getIdSet(), e));
            })
            .onErrorResume(OverQuotaException.class, e -> {
                no(request, responder, HumanReadableText.FAILURE_OVERQUOTA, StatusResponse.ResponseCode.overQuota());
                return ReactorUtils.logAsMono(() -> LOGGER.info("{} failed from mailbox {} to {} due to quota restriction",
                    getOperationName(), selectedMailboxId(session), targetMailbox, e));
            })
            .onErrorResume(OverQuotaException.class, e -> {
                no(request, responder, HumanReadableText.FAILURE_OVERQUOTA, StatusResponse.ResponseCode.overQuota());
                return ReactorUtils.logAsMono(() -> LOGGER.info("{} failed: quota exceeded from mailbox {} to {} for sequence-set {}",
                    getOperationName(), selectedMailboxId(session), targetMailbox, request.getIdSet(), e.getCause()));
            })
            .onErrorResume(MailboxException.class, e -> {
                no(request, responder, HumanReadableText.GENERIC_FAILURE_DURING_PROCESSING);
                return ReactorUtils.logAsMono(() -> LOGGER.error("{} failed from mailbox {} to {} for sequence-set {}",
                    getOperationName(), selectedMailboxId(session), targetMailbox, request.getIdSet(), e.getCause()));
            }).then();
    }

    /**
     * COPY (RFC 4315 section 3) carries COPYUID in its tagged OK, when messages were copied.
     */
    protected Mono<Void> respondCompletion(R request, ImapSession session, Responder responder, Optional<StatusResponse.ResponseCode> copyUid) {
        return unsolicitedResponses(session, responder, request.isUseUids())
            .then(Mono.fromRunnable(() -> copyUid.ifPresentOrElse(
                code -> okComplete(request, code, responder),
                () -> okComplete(request, responder))));
    }

    private Optional<StatusResponse.ResponseCode> copyUid(UidValidity uidValidity, List<MessageUid> sourceUids, List<IdRange> copiedRanges) {
        if (copiedRanges.isEmpty() || sourceUids.isEmpty()) {
            // Nothing was copied: no COPYUID, whose uid-sets can not be empty
            return Optional.empty();
        }
        IdRange[] sourceRanges = IdRange.mergeRanges(MessageRange.toRanges(sourceUids).stream()
                .map(IdRange::from)
                .collect(ImmutableList.toImmutableList()))
            .toArray(IdRange[]::new);
        return Optional.of(StatusResponse.ResponseCode.copyUid(uidValidity, sourceRanges, copiedRanges.toArray(IdRange[]::new)));
    }

    private Mono<Optional<StatusResponse.ResponseCode>> handleRanges(R request, ImapSession session, MailboxPath targetMailbox, MailboxSession mailboxSession) {
        return Mono.from(getMailboxManager()
            .getMailboxReactive(targetMailbox, mailboxSession))
            .flatMap(target -> {
                try {
                    UidValidity uidValidity = target.getMailboxEntity().getUidValidity();
                    return Flux.fromArray(request.getIdSet())
                        .map(Throwing.<IdRange, MessageRange>function(
                            range -> messageRange(session.getSelected(), range, request.isUseUids())
                                .orElseThrow(() -> new MessageRangeException(range.getFormattedString() + " is an invalid range")))
                            .sneakyThrow())
                        .filter(Objects::nonNull)
                        .collectList()
                        .flatMap(ranges -> {
                            // RFC 4315 section 3: COPYUID lists the source UIDs of the messages copied, not the requested set
                            List<MessageUid> sourceUids = session.getSelected().allUids().stream()
                                .filter(uid -> ranges.stream().anyMatch(range -> range.includes(uid)))
                                .collect(ImmutableList.toImmutableList());
                            return processAll(target.getId(), session.getSelected(), mailboxSession, ranges)
                                .doOnEach(ReactorUtils.logFinally(() -> AuditTrail.entry()
                                    .username(() -> mailboxSession.getUser().asString())
                                    .sessionId(() -> session.sessionId().asString())
                                    .protocol("IMAP")
                                    .action(getOperationName())
                                    .parameters(() -> ImmutableMap.of("loggedInUser", mailboxSession.getLoggedInUser().map(Username::asString).orElse(""),
                                        "targetId", target.getId().serialize(),
                                        "selectedMailboxId", session.getSelected().getMailboxId().serialize()))
                                    .log("IMAP " + getOperationName() + " succeeded.")))
                                .map(IdRange::from)
                                .collect(ImmutableList.<IdRange>toImmutableList())
                                .map(IdRange::mergeRanges)
                                .map(copiedRanges -> copyUid(uidValidity, sourceUids, copiedRanges));
                        });
                } catch (MailboxException e) {
                    return Mono.error(e);
                }
            });
    }
}
