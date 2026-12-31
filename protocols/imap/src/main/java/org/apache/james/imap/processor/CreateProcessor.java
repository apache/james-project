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

import jakarta.inject.Inject;

import org.apache.commons.lang3.StringUtils;
import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.message.response.StatusResponseFactory;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.main.PathConverter;
import org.apache.james.imap.message.request.CreateRequest;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxExistsException;
import org.apache.james.mailbox.exception.TooLongMailboxNameException;
import org.apache.james.mailbox.exception.TooManyMailboxesException;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.util.MDCBuilder;
import org.apache.james.util.ReactorUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Splitter;

import reactor.core.publisher.Mono;

public class CreateProcessor extends AbstractMailboxProcessor<CreateRequest> {
    private static final Logger LOGGER = LoggerFactory.getLogger(CreateProcessor.class);

    private final PathConverter.Factory pathConverterFactory;

    @Inject
    public CreateProcessor(MailboxManager mailboxManager, StatusResponseFactory factory,
                           MetricFactory metricFactory, PathConverter.Factory pathConverterFactory) {
        super(CreateRequest.class, mailboxManager, factory, metricFactory);
        this.pathConverterFactory = pathConverterFactory;
    }

    @Override
    protected Mono<Void> processRequestReactive(CreateRequest request, ImapSession session, Responder responder) {
        MailboxManager mailboxManager = getMailboxManager();
        char delimiter = session.getMailboxSession().getPathDelimiter();
        String delimiterString = Character.toString(delimiter);
        if (Splitter.on(delimiter).splitToStream(request.getMailboxName()).allMatch(String::isEmpty)) {
            // Empty, or made of hierarchy delimiters only
            taggedBad(request, responder, HumanReadableText.ILLEGAL_ARGUMENTS);
            return Mono.empty();
        }
        // RFC 3501 6.3.3: a name suffixed with the hierarchy delimiter creates the name without it
        String mailboxName = StringUtils.removeEnd(request.getMailboxName(), delimiterString);

        return Mono.fromCallable(() -> pathConverterFactory.forSession(session).buildFullPath(mailboxName))
            .flatMap(requestedPath -> newMailboxPath(requestedPath, session))
            .flatMap(mailboxPath -> Mono.from(mailboxManager.createMailboxReactive(mailboxPath, session.getMailboxSession())))
            .switchIfEmpty(Mono.fromRunnable(() -> taggedBad(request, responder, HumanReadableText.FAILURE_MAILBOX_NAME)))
            .flatMap(mailboxId -> unsolicitedResponses(session, responder, false)
                .then(Mono.fromRunnable(() -> okComplete(request, StatusResponse.ResponseCode.mailboxId(mailboxId), responder))))
            .onErrorResume(MailboxExistsException.class, e -> {
                no(request, responder, HumanReadableText.MAILBOX_EXISTS);
                return ReactorUtils.logAsMono(() -> LOGGER.debug("Create failed for mailbox {} as it already exists", request.getMailboxName(), e));
            })
            .onErrorResume(TooLongMailboxNameException.class, e -> {
                taggedBad(request, responder, HumanReadableText.FAILURE_MAILBOX_NAME);
                return ReactorUtils.logAsMono(() -> LOGGER.debug("The mailbox name length is over limit: {}", request.getMailboxName(), e));
            })
            .onErrorResume(TooManyMailboxesException.class, e -> {
                no(request, responder, HumanReadableText.TOO_MANY_MAILBOXES, StatusResponse.ResponseCode.limit());
                return ReactorUtils.logAsMono(() -> LOGGER.info("Create failed for mailbox {}: {}", request.getMailboxName(), e.getMessage()));
            })
            .onErrorResume(MailboxException.class, e -> {
                no(request, responder, HumanReadableText.GENERIC_FAILURE_DURING_PROCESSING);
                return ReactorUtils.logAsMono(() -> LOGGER.error("Create failed for mailbox {}", request.getMailboxName(), e));
            })
            .then();
    }

    @Override
    protected MDCBuilder mdc(CreateRequest request) {
        return MDCBuilder.create()
            .addToContext(MDCBuilder.ACTION, "CREATE")
            .addToContext("mailbox", request.getMailboxName());
    }
}
