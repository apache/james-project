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

import static java.nio.charset.StandardCharsets.UTF_8;

import jakarta.inject.Inject;

import org.apache.james.core.Username;
import org.apache.james.mailbox.DelegatedSendAs;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.ReadOnlyAnnotationPredicate;
import org.apache.james.mailbox.exception.MailboxExistsException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.model.MailboxAnnotation;
import org.apache.james.mailbox.model.MailboxAnnotationKey;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.store.mail.AnnotationMapper;

import com.google.common.collect.ImmutableSet;
import com.google.common.hash.Hashing;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Records the restriction of a delegatee to sending on behalf of the delegator as a private annotation of the
 * delegator INBOX, one per restricted delegatee: without such an annotation the delegatee can send as the delegator,
 * hence no migration. INBOX cannot be deleted, and renaming it moves these annotations to the new INBOX
 * (see {@link org.apache.james.mailbox.MailboxAnnotationManager#moveReadOnlyAnnotations}).
 *
 * <p>A delegated session acts as the owner of the account: these annotations are read-only (see
 * {@link #READ_ONLY_ANNOTATIONS}), so that neither the delegatee nor any IMAP client can lift the restriction. This
 * class writes them through the {@link AnnotationMapper}, as the {@link org.apache.james.mailbox.MailboxManager}
 * refuses to.</p>
 */
public class DelegatedSendAsImpl implements DelegatedSendAs {
    public static final MailboxAnnotationKey RESTRICTIONS = new MailboxAnnotationKey("/private/vendor/apache/james/delegation/onbehalf");
    public static final ReadOnlyAnnotationPredicate READ_ONLY_ANNOTATIONS = RESTRICTIONS::isAncestorOrIsEqual;

    // Annotation keys only allow [a-zA-Z0-9/]: the delegatee is hashed, and kept as the value
    public static MailboxAnnotationKey restrictionKey(Username delegatee) {
        return new MailboxAnnotationKey(RESTRICTIONS.asString() + "/" + Hashing.sha256().hashString(delegatee.asString(), UTF_8));
    }

    private final MailboxManager mailboxManager;
    private final MailboxSessionMapperFactory mapperFactory;

    @Inject
    public DelegatedSendAsImpl(MailboxManager mailboxManager, MailboxSessionMapperFactory mapperFactory) {
        this.mailboxManager = mailboxManager;
        this.mapperFactory = mapperFactory;
    }

    @Override
    public Mono<Boolean> canSendAs(Username delegator, Username delegatee) {
        // Without INBOX, there is no restriction
        return Flux.from(mailboxManager.getAnnotationsByKeysReactive(MailboxPath.inbox(delegator), mailboxManager.createSystemSession(delegator),
                ImmutableSet.of(restrictionKey(delegatee))))
            .hasElements()
            .map(restricted -> !restricted)
            .onErrorResume(MailboxNotFoundException.class, e -> Mono.just(true));
    }

    @Override
    public Mono<Void> setSendAs(Username delegator, Username delegatee, boolean sendAs) {
        MailboxSession session = mailboxManager.createSystemSession(delegator);
        MailboxPath inbox = MailboxPath.inbox(delegator);
        return Mono.from(mailboxManager.mailboxExists(inbox, session))
            .flatMap(exists -> {
                if (sendAs) {
                    // No INBOX: no restriction to lift
                    return exists ? update(inbox, session, MailboxAnnotation.nil(restrictionKey(delegatee))) : Mono.empty();
                }
                // A delegator who never logged in has no INBOX yet: it is created as upon their first login, the
                // restriction must not be lost
                Mono<Void> provisionInbox = exists ? Mono.empty() : Mono.from(mailboxManager.createMailboxReactive(inbox, session))
                    .onErrorResume(MailboxExistsException.class, e -> Mono.empty())
                    .then();
                return provisionInbox.then(update(inbox, session, MailboxAnnotation.newInstance(restrictionKey(delegatee), delegatee.asString())));
            });
    }

    private Mono<Void> update(MailboxPath inbox, MailboxSession session, MailboxAnnotation annotation) {
        AnnotationMapper annotationMapper = mapperFactory.getAnnotationMapper(session);
        return mapperFactory.getMailboxMapper(session).findMailboxByPath(inbox)
            .switchIfEmpty(Mono.error(() -> new MailboxNotFoundException(inbox)))
            .flatMap(mailbox -> {
                if (annotation.isNil()) {
                    return Mono.from(annotationMapper.deleteAnnotationReactive(mailbox.getMailboxId(), annotation.getKey()));
                }
                return Mono.from(annotationMapper.insertAnnotationReactive(mailbox.getMailboxId(), annotation));
            });
    }
}
