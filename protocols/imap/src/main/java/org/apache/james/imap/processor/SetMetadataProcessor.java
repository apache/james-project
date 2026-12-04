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
import java.util.Optional;

import jakarta.inject.Inject;

import org.apache.james.imap.api.ImapConstants;
import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.message.Capability;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.message.response.StatusResponseFactory;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.main.PathConverter;
import org.apache.james.imap.message.request.SetMetadataRequest;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.exception.AnnotationException;
import org.apache.james.mailbox.exception.AnnotationTooBigException;
import org.apache.james.mailbox.exception.InsufficientRightsException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.PrivateAnnotationException;
import org.apache.james.mailbox.exception.TooManyAnnotationsException;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.util.MDCBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Mono;

/**
 * Support for RFC-5464 IMAP METADATA (SETMETADATA command)
 *
 * CF https://www.rfc-editor.org/rfc/rfc5464.html
 */
public class SetMetadataProcessor extends AbstractMailboxProcessor<SetMetadataRequest> implements CapabilityImplementingProcessor {
    private static final Logger LOGGER = LoggerFactory.getLogger(SetMetadataProcessor.class);
    private final ImmutableList<Capability> capabilities;

    private final PathConverter.Factory pathConverterFactory;

    @Inject
    public SetMetadataProcessor(MailboxManager mailboxManager, StatusResponseFactory factory,
                                MetricFactory metricFactory, PathConverter.Factory pathConverterFactory) {
        super(SetMetadataRequest.class, mailboxManager, factory, metricFactory);
        this.pathConverterFactory = pathConverterFactory;
        this.capabilities = computeCapabilities();
    }

    @Override
    public List<Capability> getImplementedCapabilities(ImapSession session) {
        return capabilities;
    }

    private ImmutableList<Capability> computeCapabilities() {
        return Optional.ofNullable(getMailboxManager().getSupportedMailboxCapabilities())
            .map(capabilities -> capabilities.contains(MailboxManager.MailboxCapabilities.Annotation))
            .map(annotationCap -> ImmutableList.of(ImapConstants.SUPPORTS_ANNOTATION))
            .orElseGet(ImmutableList::of);
    }

    @Override
    protected Mono<Void> processRequestReactive(SetMetadataRequest request, ImapSession session, Responder responder) {
        if (request.getMailboxName().isEmpty()) {
            // RFC 5464 section 4.3: "" designates the server annotations, which are not stored
            return Mono.fromRunnable(() -> respondServerAnnotationsUnsupported(request, responder));
        }
        MailboxPath requestedPath = pathConverterFactory.forSession(session).buildFullPath(request.getMailboxName());
        return existingMailboxPath(requestedPath, session)
            .flatMap(mailboxPath -> processRequestReactive(request, session, responder, mailboxPath));
    }

    private Mono<Void> processRequestReactive(SetMetadataRequest request, ImapSession session, Responder responder, MailboxPath mailboxPath) {
        final MailboxManager mailboxManager = getMailboxManager();
        final MailboxSession mailboxSession = session.getMailboxSession();
        final String mailboxName = request.getMailboxName();

        return Mono.from(mailboxManager.updateAnnotationsReactive(mailboxPath, mailboxSession, request.getMailboxAnnotations()))
            .then(Mono.fromRunnable(() -> okComplete(request, responder)).then())
            .doOnEach(logOnError(MailboxException.class,
                e -> LOGGER.info("{} failed for mailbox {}", request.getCommand().getName(), mailboxName, e)))
            .onErrorResume(MailboxNotFoundException.class,
                error -> Mono.fromRunnable(() -> no(request, responder, HumanReadableText.FAILURE_NO_SUCH_MAILBOX, StatusResponse.ResponseCode.tryCreate())))
            .onErrorResume(InsufficientRightsException.class,
                error -> respondInsufficientRights(request, responder, mailboxPath, mailboxSession, Optional.of(StatusResponse.ResponseCode.tryCreate())))
            .onErrorResume(PrivateAnnotationException.class,
                error -> Mono.fromRunnable(() -> no(request, responder, new HumanReadableText(HumanReadableText.MAILBOX_ANNOTATION_KEY, error.getMessage()),
                    StatusResponse.ResponseCode.metadataNoPrivate())))
            .onErrorResume(AnnotationTooBigException.class,
                error -> Mono.fromRunnable(() -> no(request, responder, new HumanReadableText(HumanReadableText.MAILBOX_ANNOTATION_KEY, error.getMessage()),
                    StatusResponse.ResponseCode.metadataMaxsize(error.getMaximumSize()))))
            .onErrorResume(TooManyAnnotationsException.class,
                error -> Mono.fromRunnable(() -> no(request, responder, new HumanReadableText(HumanReadableText.MAILBOX_ANNOTATION_KEY, error.getMessage()),
                    StatusResponse.ResponseCode.metadataTooMany())))
            .onErrorResume(AnnotationException.class,
                error -> Mono.fromRunnable(() -> no(request, responder, new HumanReadableText(HumanReadableText.MAILBOX_ANNOTATION_KEY, error.getMessage()))))
            .onErrorResume(MailboxException.class,
                error -> Mono.fromRunnable(() -> no(request, responder, HumanReadableText.GENERIC_FAILURE_DURING_PROCESSING)));
    }

    private void respondServerAnnotationsUnsupported(SetMetadataRequest request, Responder responder) {
        boolean setsPrivateEntries = request.getMailboxAnnotations().stream()
            .anyMatch(annotation -> annotation.getKey().isPrivate());
        if (setsPrivateEntries) {
            no(request, responder, HumanReadableText.SERVER_ANNOTATIONS_UNSUPPORTED, StatusResponse.ResponseCode.metadataNoPrivate());
        } else {
            no(request, responder, HumanReadableText.SERVER_ANNOTATIONS_UNSUPPORTED);
        }
    }

    @Override
    protected MDCBuilder mdc(SetMetadataRequest request) {
        return MDCBuilder.create()
            .addToContext(MDCBuilder.ACTION, "SET_ANNOTATION")
            .addToContext("mailbox", request.getMailboxName())
            .addToContext("annotations", request.getMailboxAnnotations().toString());
    }
}
