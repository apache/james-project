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

import java.util.List;

import jakarta.inject.Inject;

import org.apache.james.imap.api.ImapConstants;
import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.message.Capability;
import org.apache.james.imap.api.message.response.StatusResponse.ResponseCode;
import org.apache.james.imap.api.message.response.StatusResponseFactory;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.main.PathConverter;
import org.apache.james.imap.message.MailboxName;
import org.apache.james.imap.message.request.SetACLRequest;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.acl.ACLEntriesLimit;
import org.apache.james.mailbox.exception.DifferentDomainException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.util.FunctionalUtils;
import org.apache.james.util.MDCBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Mono;

/**
 * SETACL Processor.
 */
public class SetACLProcessor extends AbstractMailboxProcessor<SetACLRequest> implements CapabilityImplementingProcessor {
    private static final Logger LOGGER = LoggerFactory.getLogger(SetACLProcessor.class);

    private static final List<Capability> CAPABILITIES = ImmutableList.of(ImapConstants.SUPPORTS_ACL);

    private final PathConverter.Factory pathConverterFactory;

    @Inject
    public SetACLProcessor(MailboxManager mailboxManager, StatusResponseFactory factory,
                           MetricFactory metricFactory, PathConverter.Factory pathConverterFactory) {
        super(SetACLRequest.class, mailboxManager, factory, metricFactory);
        this.pathConverterFactory = pathConverterFactory;
    }

    @Override
    protected Mono<Void> processRequestReactive(SetACLRequest request, ImapSession session, Responder responder) {
        if (!mayChangeRights(session)) {
            no(request, responder, HumanReadableText.DELEGATED_SESSION_CANNOT_CHANGE_ACL);
            return Mono.empty();
        }
        MailboxPath requestedPath = pathConverterFactory.forSession(session).buildFullPath(request.getMailboxName().asString());
        return existingMailboxPath(requestedPath, session)
            .flatMap(mailboxPath -> processRequestReactive(request, session, responder, mailboxPath));
    }

    private Mono<Void> processRequestReactive(SetACLRequest request, ImapSession session, Responder responder, MailboxPath mailboxPath) {
        final MailboxManager mailboxManager = getMailboxManager();
        final MailboxSession mailboxSession = session.getMailboxSession();
        MailboxName mailboxName = request.getMailboxName();
        return checkLookupRight(request, responder, mailboxManager, mailboxSession, mailboxPath)
            .filter(FunctionalUtils.identityPredicate())
            .flatMap(hasLookupRight -> checkAdminRight(request, responder, mailboxManager, mailboxSession, mailboxName, mailboxPath))
            .filter(FunctionalUtils.identityPredicate())
            .filterWhen(hasAdminRight -> checkACLEntriesLimit(request, responder, mailboxManager, mailboxSession, mailboxPath))
            .flatMap(hasAdminRight -> applyRight(mailboxManager, mailboxSession, request, mailboxPath)
                .then(Mono.fromRunnable(() -> okComplete(request, responder)))
                .then())
            .onErrorResume(UnsupportedRightException.class,
                error -> Mono.fromRunnable(() -> taggedBad(request, responder,
                    new HumanReadableText(
                        HumanReadableText.UNSUPPORTED_RIGHT_KEY,
                        HumanReadableText.UNSUPPORTED_RIGHT_DEFAULT_VALUE,
                        error.getUnsupportedRight()))))
            .onErrorResume(MailboxNotFoundException.class,
                error -> Mono.fromRunnable(() -> no(request, responder, HumanReadableText.MAILBOX_NOT_FOUND)))
            .onErrorResume(DifferentDomainException.class,
                error -> Mono.fromRunnable(() -> no(request, responder, differentDomainText(request))))
            .doOnEach(logOnError(MailboxException.class, e -> LOGGER.error("{} failed for mailbox {}", request.getCommand().getName(), mailboxName, e)))
            .onErrorResume(MailboxException.class,
                error -> Mono.fromRunnable(() -> no(request, responder, HumanReadableText.GENERIC_FAILURE_DURING_PROCESSING)));
    }

    private HumanReadableText differentDomainText(SetACLRequest request) {
        if (request.getAclCommand().getEntryKey().getNameType() == MailboxACL.NameType.special) {
            return HumanReadableText.ONLY_POST_RIGHT_FOR_ANYONE;
        }
        return HumanReadableText.NO_CROSS_DOMAIN_RIGHTS;
    }

    private Mono<Void> applyRight(MailboxManager mailboxManager,
                                  MailboxSession mailboxSession,
                                  SetACLRequest request,
                                  MailboxPath mailboxPath) {
        return Mono.from(mailboxManager.applyRightsCommandReactive(
                mailboxPath,
                request.getAclCommand(),
                mailboxSession));
    }

    private Mono<Boolean> checkACLEntriesLimit(SetACLRequest request, Responder responder, MailboxManager mailboxManager, MailboxSession mailboxSession, MailboxPath mailboxPath) {
        if (ACLEntriesLimit.CONFIGURED.isUnlimited() || request.getAclCommand().getEditMode() == MailboxACL.EditMode.REMOVE) {
            return Mono.just(true);
        }
        return Mono.from(mailboxManager.listRightsReactive(mailboxPath, mailboxSession))
            .map(Throwing.<MailboxACL, Boolean>function(acl -> !ACLEntriesLimit.CONFIGURED.isExceeded(acl, request.getAclCommand())).sneakyThrow())
            .doOnNext(accepted -> {
                if (!accepted) {
                    no(request, responder, HumanReadableText.TOO_MANY_ACL_ENTRIES, ResponseCode.limit());
                }
            });
    }

    private Mono<Boolean> checkAdminRight(SetACLRequest request, Responder responder, MailboxManager mailboxManager, MailboxSession mailboxSession, MailboxName mailboxName, MailboxPath mailboxPath) {
        return Mono.from(mailboxManager.hasRightReactive(mailboxPath, MailboxACL.Right.Administer, mailboxSession))
            .doOnNext(hasRight -> {
                if (!hasRight) {
                    no(request, responder,
                        new HumanReadableText(
                            HumanReadableText.UNSUFFICIENT_RIGHTS_KEY,
                            HumanReadableText.UNSUFFICIENT_RIGHTS_DEFAULT_VALUE,
                            MailboxACL.Right.Administer.toString(),
                            request.getCommand().getName(),
                            mailboxName.asString()));
                }
            });
    }

    private Mono<Boolean> checkLookupRight(SetACLRequest request, Responder responder, MailboxManager mailboxManager, MailboxSession mailboxSession, MailboxPath mailboxPath) {
        return Mono.from(mailboxManager.hasRightReactive(mailboxPath, MailboxACL.Right.Lookup, mailboxSession))
            .doOnNext(hasRight -> {
                if (!hasRight) {
                    no(request, responder, HumanReadableText.MAILBOX_NOT_FOUND);
                }
            });
    }

    @Override
    public List<Capability> getImplementedCapabilities(ImapSession session) {
        return CAPABILITIES;
    }

    @Override
    protected MDCBuilder mdc(SetACLRequest request) {
        return MDCBuilder.create()
            .addToContext(MDCBuilder.ACTION, "SET_ACL")
            .addToContext("mailbox", request.getMailboxName().asString())
            .addToContext("ACL command", request.getAclCommand().toString());
    }
}
