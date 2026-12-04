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

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import jakarta.inject.Inject;

import org.apache.james.mailbox.MailboxAnnotationManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.ReadOnlyAnnotationPredicate;
import org.apache.james.mailbox.exception.AnnotationException;
import org.apache.james.mailbox.exception.AnnotationTooBigException;
import org.apache.james.mailbox.exception.InsufficientRightsException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.PrivateAnnotationException;
import org.apache.james.mailbox.exception.TooManyAnnotationsException;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.MailboxAnnotation;
import org.apache.james.mailbox.model.MailboxAnnotationKey;
import org.apache.james.mailbox.model.MailboxConstants;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.store.mail.AnnotationMapper;
import org.reactivestreams.Publisher;

import com.google.common.collect.ImmutableMap;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class StoreMailboxAnnotationManager implements MailboxAnnotationManager {

    private final MailboxSessionMapperFactory mailboxSessionMapperFactory;
    private final StoreRightManager rightManager;
    private final int limitOfAnnotations;
    private final int limitAnnotationSize;
    private final ReadOnlyAnnotationPredicate readOnlyPredicate;

    @Inject
    public StoreMailboxAnnotationManager(MailboxSessionMapperFactory mailboxSessionMapperFactory,
                                         StoreRightManager rightManager,
                                         ReadOnlyAnnotationPredicate readOnlyPredicate) {
        this(mailboxSessionMapperFactory,
            rightManager,
            MailboxConstants.DEFAULT_LIMIT_ANNOTATIONS_ON_MAILBOX,
            MailboxConstants.DEFAULT_LIMIT_ANNOTATION_SIZE,
            readOnlyPredicate);
    }

    public StoreMailboxAnnotationManager(MailboxSessionMapperFactory mailboxSessionMapperFactory, StoreRightManager rightManager) {
        this(mailboxSessionMapperFactory, rightManager, ReadOnlyAnnotationPredicate.ALLOW_ALL);
    }

    public StoreMailboxAnnotationManager(MailboxSessionMapperFactory mailboxSessionMapperFactory,
                                         StoreRightManager rightManager,
                                         int limitOfAnnotations,
                                         int limitAnnotationSize) {
        this(mailboxSessionMapperFactory, rightManager, limitOfAnnotations, limitAnnotationSize,
            ReadOnlyAnnotationPredicate.ALLOW_ALL);
    }

    public StoreMailboxAnnotationManager(MailboxSessionMapperFactory mailboxSessionMapperFactory,
                                         StoreRightManager rightManager,
                                         int limitOfAnnotations,
                                         int limitAnnotationSize,
                                         ReadOnlyAnnotationPredicate readOnlyPredicate) {
        this.mailboxSessionMapperFactory = mailboxSessionMapperFactory;
        this.rightManager = rightManager;
        this.limitOfAnnotations = limitOfAnnotations;
        this.limitAnnotationSize = limitAnnotationSize;
        this.readOnlyPredicate = readOnlyPredicate;
    }

    @Override
    public List<MailboxAnnotation> getAllAnnotations(MailboxPath mailboxPath, MailboxSession session) throws MailboxException {
        return MailboxReactorUtils.block(getAllAnnotationsReactive(mailboxPath, session).collectList());
    }

    @Override
    public Flux<MailboxAnnotation> getAllAnnotationsReactive(MailboxPath mailboxPath, MailboxSession session) {
        AnnotationMapper annotationMapper = mailboxSessionMapperFactory.getAnnotationMapper(session);
        return checkThenGetMailbox(mailboxPath, session, Right.Read)
            .switchIfEmpty(Mono.error(new MailboxNotFoundException(mailboxPath)))
            .flatMapMany(mailbox -> annotationMapper.executeReactive(Flux.from(annotationMapper.getAllAnnotationsReactive(mailbox.getMailboxId()))
                    .collectList())
                .flatMapIterable(Function.identity())
                .filter(annotation -> isVisible(annotation.getKey(), mailbox, session)));
    }

    @Override
    public List<MailboxAnnotation> getAnnotationsByKeys(MailboxPath mailboxPath, MailboxSession session, final Set<MailboxAnnotationKey> keys)
        throws MailboxException {
        return MailboxReactorUtils.block(getAnnotationsByKeysReactive(mailboxPath, session, keys).collectList());
    }

    @Override
    public Flux<MailboxAnnotation> getAnnotationsByKeysReactive(MailboxPath mailboxPath, MailboxSession session, Set<MailboxAnnotationKey> keys) {
        AnnotationMapper annotationMapper = mailboxSessionMapperFactory.getAnnotationMapper(session);

        return checkThenGetMailbox(mailboxPath, session, Right.Read)
            .switchIfEmpty(Mono.error(new MailboxNotFoundException(mailboxPath)))
            .flatMapMany(mailbox -> annotationMapper.executeReactive(Flux.from(annotationMapper.getAnnotationsByKeysReactive(mailbox.getMailboxId(), keys))
                    .collectList())
                .flatMapIterable(Function.identity())
                .filter(annotation -> isVisible(annotation.getKey(), mailbox, session)));
    }

    @Override
    public void updateAnnotations(MailboxPath mailboxPath, MailboxSession session, List<MailboxAnnotation> mailboxAnnotations)
        throws MailboxException {
        MailboxReactorUtils.block(updateAnnotationsReactive(mailboxPath, session, mailboxAnnotations));
    }

    @Override
    public Mono<Void> updateAnnotationsReactive(MailboxPath mailboxPath, MailboxSession session, List<MailboxAnnotation> mailboxAnnotations) {
        AnnotationMapper annotationMapper = mailboxSessionMapperFactory.getAnnotationMapper(session);
        return annotationMapper.executeReactive(checkThenGetMailbox(mailboxPath, session, Right.Read, Right.Write)
                .switchIfEmpty(Mono.error(new MailboxNotFoundException(mailboxPath)))
            .flatMap(mailbox -> checkPrivateAnnotationsCanBeSet(mailbox, session, mailboxAnnotations))
            .map(Mailbox::getMailboxId)
            .flatMap(mailboxId -> checkAnnotationsCanBeUpdated(mailboxId, mailboxAnnotations, annotationMapper)
                .then(Flux.fromIterable(mailboxAnnotations)
                    .concatMap(annotation -> {
                        if (annotation.isNil()) {
                            return Mono.from(annotationMapper.deleteAnnotationReactive(mailboxId, annotation.getKey()));
                        }
                        return Mono.from(annotationMapper.insertAnnotationReactive(mailboxId, annotation));
                    })
                    .then())));
    }

    /**
     * RFC 5464 section 4.3: when an entry can not be set, no entry of the command is changed. Every entry is thus
     * checked before any write.
     */
    private Mono<Void> checkAnnotationsCanBeUpdated(MailboxId mailboxId, List<MailboxAnnotation> mailboxAnnotations, AnnotationMapper annotationMapper) {
        Optional<MailboxAnnotation> readOnlyAnnotation = mailboxAnnotations.stream()
            .filter(annotation -> readOnlyPredicate.isReadOnly(annotation.getKey()))
            .findFirst();
        if (readOnlyAnnotation.isPresent()) {
            return Mono.error(new AnnotationException("annotation is read-only: " + readOnlyAnnotation.get().getKey().asString()));
        }
        if (mailboxAnnotations.stream().anyMatch(annotation -> annotation.size() > limitAnnotationSize)) {
            return Mono.error(new AnnotationTooBigException(limitAnnotationSize));
        }
        return checkAnnotationCount(mailboxId, mailboxAnnotations, annotationMapper);
    }

    private Mono<Void> checkAnnotationCount(MailboxId mailboxId, List<MailboxAnnotation> mailboxAnnotations, AnnotationMapper annotationMapper) {
        // The last value given for a key is the one stored once the command is applied
        Collection<MailboxAnnotation> finalAnnotations = mailboxAnnotations.stream()
            .collect(ImmutableMap.toImmutableMap(MailboxAnnotation::getKey, Function.identity(), (first, last) -> last))
            .values();

        return Flux.fromIterable(finalAnnotations)
            .concatMap(annotation -> Mono.from(annotationMapper.existReactive(mailboxId, annotation))
                .map(exists -> countChange(annotation, exists)))
            .collectList()
            .flatMap(countChanges -> {
                boolean addsAnnotation = countChanges.stream().anyMatch(change -> change > 0);
                if (!addsAnnotation) {
                    return Mono.empty();
                }
                int countChange = countChanges.stream().mapToInt(Integer::intValue).sum();
                return Mono.from(annotationMapper.countAnnotationsReactive(mailboxId))
                    .filter(count -> count + countChange > limitOfAnnotations)
                    // Read-only annotations are managed by the server: the user, who cannot remove them, is not charged
                    .flatMap(count -> Flux.from(annotationMapper.getAllAnnotationsReactive(mailboxId))
                        .filter(stored -> !readOnlyPredicate.isReadOnly(stored.getKey()))
                        .count())
                    .filter(count -> count + countChange > limitOfAnnotations)
                    .flatMap(limited -> Mono.<Void>error(new TooManyAnnotationsException()));
            });
    }

    private int countChange(MailboxAnnotation annotation, boolean exists) {
        if (annotation.isNil()) {
            return exists ? -1 : 0;
        }
        return exists ? 0 : 1;
    }

    @Override
    public Mono<Void> moveReadOnlyAnnotations(MailboxId from, Publisher<MailboxId> to, MailboxSession session) {
        AnnotationMapper annotationMapper = mailboxSessionMapperFactory.getAnnotationMapper(session);

        return Flux.from(annotationMapper.getAllAnnotationsReactive(from))
            .filter(annotation -> readOnlyPredicate.isReadOnly(annotation.getKey()))
            .collectList()
            .filter(annotations -> !annotations.isEmpty())
            .flatMap(annotations -> Mono.from(to)
                .flatMap(toId -> Flux.fromIterable(annotations)
                    .concatMap(annotation -> Mono.from(annotationMapper.insertAnnotationReactive(toId, annotation))
                        .then(Mono.from(annotationMapper.deleteAnnotationReactive(from, annotation.getKey()))))
                    .then()));
    }

    @Override
    public List<MailboxAnnotation> getAnnotationsByKeysWithOneDepth(MailboxPath mailboxPath, MailboxSession session,
                                                                    Set<MailboxAnnotationKey> keys) throws MailboxException {
        return MailboxReactorUtils.block(getAnnotationsByKeysWithOneDepthReactive(mailboxPath, session, keys).collectList());
    }

    @Override
    public Flux<MailboxAnnotation> getAnnotationsByKeysWithOneDepthReactive(MailboxPath mailboxPath, MailboxSession session, Set<MailboxAnnotationKey> keys) {
        AnnotationMapper annotationMapper = mailboxSessionMapperFactory.getAnnotationMapper(session);
        return checkThenGetMailbox(mailboxPath, session, Right.Read)
            .switchIfEmpty(Mono.error(new MailboxNotFoundException(mailboxPath)))
            .flatMapMany(mailbox -> annotationMapper.executeReactive(Flux.from(annotationMapper.getAnnotationsByKeysWithOneDepthReactive(mailbox.getMailboxId(), keys))
                    .collectList())
                .flatMapIterable(Function.identity())
                .filter(annotation -> isVisible(annotation.getKey(), mailbox, session)));
    }

    @Override
    public List<MailboxAnnotation> getAnnotationsByKeysWithAllDepth(MailboxPath mailboxPath, MailboxSession session,
                                                                    Set<MailboxAnnotationKey> keys) throws MailboxException {
        return MailboxReactorUtils.block(getAnnotationsByKeysWithAllDepthReactive(mailboxPath, session, keys).collectList());
    }

    @Override
    public Flux<MailboxAnnotation> getAnnotationsByKeysWithAllDepthReactive(MailboxPath mailboxPath, MailboxSession session, Set<MailboxAnnotationKey> keys) {
        AnnotationMapper annotationMapper = mailboxSessionMapperFactory.getAnnotationMapper(session);
        return checkThenGetMailbox(mailboxPath, session, Right.Read)
            .switchIfEmpty(Mono.error(new MailboxNotFoundException(mailboxPath)))
            .flatMapMany(mailbox -> annotationMapper.executeReactive(Flux.from(annotationMapper.getAnnotationsByKeysWithAllDepthReactive(mailbox.getMailboxId(), keys))
                    .collectList())
                .flatMapIterable(Function.identity())
                .filter(annotation -> isVisible(annotation.getKey(), mailbox, session)));
    }

    private Mono<Mailbox> checkThenGetMailbox(MailboxPath mailboxPath, MailboxSession session, Right... requiredRights) {
        return mailboxSessionMapperFactory.getMailboxMapper(session).findMailboxByPath(mailboxPath)
            .flatMap(mailbox -> rightManager.myRightsReactive(mailboxPath, session)
                // A mailbox the user cannot look up is reported as not found
                .filter(rights -> rights.contains(Right.Lookup))
                .flatMap(rights -> {
                    if (rights.contains(requiredRights)) {
                        return Mono.just(mailbox);
                    }
                    return Mono.error(new InsufficientRightsException("Not enough rights on " + mailboxPath));
                }));
    }

    /**
     * RFC 5464: a /private entry holds a value specific to each user. A single value is stored per mailbox, that of its
     * owner: it is neither visible to nor settable by the other users the mailbox is shared with.
     */
    private static boolean isVisible(MailboxAnnotationKey key, Mailbox mailbox, MailboxSession session) {
        return !key.isPrivate() || isOwner(mailbox, session);
    }

    private static boolean isOwner(Mailbox mailbox, MailboxSession session) {
        return session.getUser().equals(mailbox.getUser());
    }

    private static Mono<Mailbox> checkPrivateAnnotationsCanBeSet(Mailbox mailbox, MailboxSession session, List<MailboxAnnotation> mailboxAnnotations) {
        boolean setsPrivateAnnotations = mailboxAnnotations.stream()
            .anyMatch(annotation -> annotation.getKey().isPrivate());
        if (setsPrivateAnnotations && !isOwner(mailbox, session)) {
            return Mono.error(new PrivateAnnotationException("private annotations can only be set by the owner of the mailbox"));
        }
        return Mono.just(mailbox);
    }
}
