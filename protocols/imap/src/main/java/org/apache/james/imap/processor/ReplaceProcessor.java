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

import static org.apache.james.util.ReactorUtils.logOnError;

import java.util.Date;
import java.util.List;

import jakarta.mail.Flags;

import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.message.Capability;
import org.apache.james.imap.api.message.UidRange;
import org.apache.james.imap.api.message.response.StatusResponse.ResponseCode;
import org.apache.james.imap.api.message.response.StatusResponseFactory;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.api.process.SelectedMailbox;
import org.apache.james.imap.main.PathConverter;
import org.apache.james.imap.message.request.ReplaceRequest;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.exception.InsufficientRightsException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.MessageRangeException;
import org.apache.james.mailbox.exception.OverQuotaException;
import org.apache.james.mailbox.exception.TooManyUserFlagsException;
import org.apache.james.mailbox.model.ComposedMessageId;
import org.apache.james.mailbox.model.Content;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.UidValidity;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.util.MDCBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Mono;

/**
 * RFC-8508: IMAP Replace extension
 *
 * https://www.rfc-editor.org/rfc/rfc8508.html
 */
public class ReplaceProcessor extends AbstractMailboxProcessor<ReplaceRequest> implements CapabilityImplementingProcessor {
    private static final Logger LOGGER = LoggerFactory.getLogger(ReplaceProcessor.class);
    private static final ImmutableList<Capability> CAPABILITIES = ImmutableList.of(Capability.of("REPLACE"));

    private final PathConverter.Factory pathConverterFactory;

    public ReplaceProcessor(MailboxManager mailboxManager, StatusResponseFactory statusResponseFactory, MetricFactory metricFactory, PathConverter.Factory pathConverterFactory) {
        super(ReplaceRequest.class, mailboxManager, statusResponseFactory, metricFactory);
        this.pathConverterFactory = pathConverterFactory;
    }

    @Override
    public List<Capability> getImplementedCapabilities(ImapSession session) {
        return CAPABILITIES;
    }

    @Override
    protected Mono<Void> processRequestReactive(ReplaceRequest request, ImapSession session, Responder responder) {
        MailboxPath requestedPath = pathConverterFactory.forSession(session).buildFullPath(request.getMailboxName());
        return existingMailboxPath(requestedPath, session)
            .flatMap(mailboxPath -> processRequestReactive(request, session, responder, mailboxPath));
    }

    private Mono<Void> processRequestReactive(ReplaceRequest request, ImapSession session, Responder responder, MailboxPath mailboxPath) {
        final String mailboxName = request.getMailboxName();
        final Content messageIn = request.getMessage().asMailboxContent();
        final Date datetime = request.getDatetime();
        final Flags flags = request.getFlags();
        final MailboxManager mailboxManager = getMailboxManager();

        session.stopDetectingCommandInjection();
        if (session.getSelected().isReadOnly()) {
            // https://datatracker.ietf.org/doc/html/rfc3501#section-6.3.2
            //      No changes to the permanent state of the mailbox, including per-user state, are permitted.
            no(request, responder, HumanReadableText.MAILBOX_IS_READ_ONLY);
            return Mono.empty();
        }
        // Checked upfront so that the replacement is not appended when the base message can not be removed
        return assertCanRemoveMessagesInSelectedMailbox(session)
            .then(Mono.fromCallable(() -> baseMessageUid(request, session.getSelected())))
            .flatMap(baseMessageUid -> append(session, responder, messageIn, datetime, flags, mailboxPath, mailboxManager)
                // An unknown UID may be the one assigned to the replacement, which must be kept
                .filter(replacement -> !isInSelectedMailbox(replacement, baseMessageUid, session))
                .flatMap(replacement -> deleteBaseMessage(baseMessageUid, session)))
            .then(Mono.defer(() -> unsolicitedResponses(session, responder, request.isUseUid())))
            .then(Mono.fromRunnable(() -> okComplete(request, responder))).then()
            .doOnEach(logOnError(MailboxNotFoundException.class, e -> LOGGER.debug("Append failed for mailbox {}", mailboxPath, e)))
            .onErrorResume(MailboxNotFoundException.class, e -> {
                // Indicates that the mailbox does not exist
                // So TRY CREATE
                no(request, responder, HumanReadableText.FAILURE_NO_SUCH_MAILBOX, ResponseCode.tryCreate());
                return Mono.empty();
            })
            .doOnEach(logOnError(OverQuotaException.class, e -> LOGGER.info("Append failed for mailbox {} because overquota", mailboxPath)))
            .onErrorResume(OverQuotaException.class, e -> {
                // Indicates that the mailbox does not exist
                // So TRY CREATE
                no(request, responder, HumanReadableText.FAILURE_OVERQUOTA, ResponseCode.overQuota());
                return Mono.empty();
            })
            .doOnEach(logOnError(TooManyUserFlagsException.class, e -> LOGGER.info("Replace failed for mailbox {}: {}", mailboxPath, e.getMessage())))
            .onErrorResume(TooManyUserFlagsException.class, e -> {
                no(request, responder, HumanReadableText.FAILURE_TOO_MANY_USER_FLAGS, ResponseCode.limit());
                return Mono.empty();
            })
            .doOnEach(logOnError(InsufficientRightsException.class, e -> LOGGER.info("Replace failed for mailbox {}: {}", mailboxPath, e.getMessage())))
            .onErrorResume(InsufficientRightsException.class, e -> {
                no(request, responder, HumanReadableText.UNSUFFICIENT_RIGHTS);
                return Mono.empty();
            })
            .doOnEach(logOnError(MailboxException.class, e -> LOGGER.error("Append failed for mailbox {}", mailboxPath, e)))
            .onErrorResume(MailboxException.class, e -> {
                // Some other issue
                no(request, responder, HumanReadableText.GENERIC_FAILURE_DURING_PROCESSING);
                return Mono.empty();
            });
    }

    private Mono<ComposedMessageId> append(ImapSession session, Responder responder, Content messageIn, Date datetime, Flags flags, MailboxPath mailboxPath, MailboxManager mailboxManager) {
        return Mono.from(mailboxManager.getMailboxReactive(mailboxPath, session.getMailboxSession()))
            .flatMap(mailbox -> appendToMailbox(messageIn, datetime, flags, session, mailbox, responder));
    }

    // https://www.rfc-editor.org/rfc/rfc8508.html#section-4.1
    //      The Access Control List (ACL) rights [RFC4314] required for UID REPLACE are the union of the ACL rights
    //      required for UID STORE and UID EXPUNGE in the current mailbox, and APPEND in the target mailbox.
    private Mono<Void> assertCanRemoveMessagesInSelectedMailbox(ImapSession session) {
        return getSelectedMailboxReactive(session)
            .filter(Throwing.<MessageManager>predicate(messageManager -> getMailboxManager()
                .myRights(messageManager.getMailboxEntity(), session.getMailboxSession())
                .contains(MailboxACL.Right.DeleteMessages, MailboxACL.Right.PerformExpunge)).sneakyThrow())
            .switchIfEmpty(Mono.error(() -> new InsufficientRightsException("Replacing a message requires 't' and 'e' rights on the selected mailbox")))
            .then();
    }

    private boolean isInSelectedMailbox(ComposedMessageId message, MessageUid uid, ImapSession session) {
        return message.getUid().equals(uid)
            && message.getMailboxId().equals(session.getSelected().getMailboxId());
    }

    private Mono<Void> deleteBaseMessage(MessageUid uid, ImapSession session) {
        return getSelectedMailboxReactive(session)
            .flatMap(messageManager -> messageManager.deleteReactive(ImmutableList.of(uid), session.getMailboxSession()))
            .then(Mono.fromRunnable(() -> session.getSelected().removeRecent(uid)));
    }

    // Not resolved as a range: REPLACE targets a single message, for which Long.MAX_VALUE does not stand for '*'
    private MessageUid baseMessageUid(ReplaceRequest request, SelectedMailbox selected) throws MessageRangeException {
        long id = request.getId();
        if (request.isUseUid()) {
            // https://datatracker.ietf.org/doc/html/rfc3501#section-6.4.8
            //      A non-existent unique identifier is ignored without any error message generated.
            return MessageUid.of(id);
        }
        if (id > selected.existsCount()) {
            throw new MessageRangeException("No message found with msn " + id);
        }
        return selected.uid((int) id)
            .orElseThrow(() -> new MessageRangeException("No message found with msn " + id));
    }

    private Mono<ComposedMessageId> appendToMailbox(Content message, Date datetime, Flags flagsToBeSet, ImapSession session, MessageManager mailbox, Responder responder) {
        MailboxSession mailboxSession = session.getMailboxSession();
        SelectedMailbox selectedMailbox = session.getSelected();
        boolean isSelectedMailbox = selectedMailbox.getMailboxId().equals(mailbox.getId());


        return Mono.from(mailbox.appendMessageReactive(
            MessageManager.AppendCommand.builder()
                .withInternalDate(datetime)
                .withFlags(flagsToBeSet)
                .isRecent(!isSelectedMailbox)
                .build(message), mailboxSession))
            .map(MessageManager.AppendResult::getId)
            .map(Throwing.<ComposedMessageId, ComposedMessageId>function(messageId -> {
                    if (isSelectedMailbox) {
                        selectedMailbox.addRecent(messageId.getUid());
                    }
                    return messageId;
                }).sneakyThrow())
            .flatMap(messageId -> Mono.fromCallable(() -> {
                // get folder UIDVALIDITY
                UidValidity uidValidity = mailbox.getMailboxEntity().getUidValidity();
                ResponseCode responseCode = ResponseCode.appendUid(uidValidity, new UidRange[]{new UidRange(messageId.getUid())});
                responder.respond(getStatusResponseFactory()
                    .untaggedOk(HumanReadableText.REPLACE_READY, responseCode));
                return messageId;
            }));
    }

    @Override
    protected MDCBuilder mdc(ReplaceRequest request) {
        return MDCBuilder.create()
            .addToContext(MDCBuilder.ACTION, "REPLACE")
            .addToContext("mailbox", request.getMailboxName())
            .addToContext("id", Long.toString(request.getId()));
    }
}
