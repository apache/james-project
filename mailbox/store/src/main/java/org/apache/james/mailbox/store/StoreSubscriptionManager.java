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
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.inject.Inject;

import org.apache.james.events.EventBus;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.RequestAware;
import org.apache.james.mailbox.SubscriptionManager;
import org.apache.james.mailbox.acl.UnionMailboxACLResolver;
import org.apache.james.mailbox.events.MailboxIdRegistrationKey;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.SubscriptionException;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.store.event.EventFactory;
import org.apache.james.mailbox.store.transaction.Mapper;
import org.apache.james.mailbox.store.user.SubscriptionMapper;
import org.apache.james.mailbox.store.user.SubscriptionMapperFactory;
import org.apache.james.mailbox.store.user.model.Subscription;
import org.reactivestreams.Publisher;

import com.google.common.collect.ImmutableSet;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Manages subscriptions for Users and Mailboxes.
 *
 * A {@link ImplicitRightsProvider} may subscribe the user by default to the mailboxes it shares, without any stored entry.
 * On the path of such a mailbox, a stored entry means the opposite: the user hid it. Unsubscribing there stores the entry,
 * subscribing deletes it.
 */
public class StoreSubscriptionManager implements SubscriptionManager {
    private static final int INITIAL_SIZE = 32;

    protected SubscriptionMapperFactory mapperFactory;
    private final MailboxSessionMapperFactory mailboxSessionMapperFactory;
    private final EventBus eventBus;
    private final StoreRightManager storeRightManager;

    @Inject
    public StoreSubscriptionManager(SubscriptionMapperFactory mapperFactory,
                                    MailboxSessionMapperFactory mailboxSessionMapperFactory,
                                    EventBus eventBus,
                                    StoreRightManager storeRightManager) {
        this.mapperFactory = mapperFactory;
        this.mailboxSessionMapperFactory = mailboxSessionMapperFactory;
        this.eventBus = eventBus;
        this.storeRightManager = storeRightManager;
    }

    public StoreSubscriptionManager(SubscriptionMapperFactory mapperFactory,
                                    MailboxSessionMapperFactory mailboxSessionMapperFactory,
                                    EventBus eventBus) {
        this(mapperFactory, mailboxSessionMapperFactory, eventBus,
            new StoreRightManager(mailboxSessionMapperFactory, new UnionMailboxACLResolver(), eventBus));
    }

    @Override
    public void subscribe(MailboxSession session, MailboxPath mailbox) throws SubscriptionException {
        SubscriptionMapper mapper = mapperFactory.getSubscriptionMapper(session);
        try {
            if (storeRightManager.isSubscribedByDefault(mailbox, session)) {
                // Subscribing removes the opt-out
                mapper.execute(Mapper.toTransaction(() -> mapper.delete(new Subscription(session.getUser(), mailbox.asEscapedString()))));
            } else {
                mapper.execute(Mapper.toTransaction(() -> {
                    Subscription newSubscription = new Subscription(session.getUser(), mailbox.asEscapedString());
                    mapper.save(newSubscription);
                }));
            }
        } catch (MailboxException e) {
            throw new SubscriptionException(e);
        }
        dispatchSubscribedEvent(session, mailbox).block();
    }

    @Override
    public Publisher<Void> subscribeReactive(MailboxPath mailbox, MailboxSession session) {
        try {
            SubscriptionMapper mapper = mapperFactory.getSubscriptionMapper(session);
            Subscription subscription = new Subscription(session.getUser(), mailbox.asEscapedString());
            if (storeRightManager.isSubscribedByDefault(mailbox, session)) {
                // Subscribing removes the opt-out
                return mapper.executeReactive(mapper.deleteReactive(subscription))
                    .then(dispatchSubscribedEvent(session, mailbox));
            }
            return mapper.executeReactive(mapper.saveReactive(subscription))
                .then(dispatchSubscribedEvent(session, mailbox));
        } catch (SubscriptionException e) {
            return Mono.error(e);
        }
    }

    private Mono<Void> dispatchSubscribedEvent(MailboxSession session, MailboxPath mailboxPath) {
        return mailboxSessionMapperFactory.getMailboxMapper(session)
            .findMailboxByPath(mailboxPath)
            .filter(mailbox -> isVisible(session, mailbox))
            .flatMap(mailbox -> eventBus.dispatch(EventFactory.mailboxSubscribed()
                    .randomEventId()
                    .mailboxSession(session)
                    .mailbox(mailbox)
                    .build(),
                new MailboxIdRegistrationKey(mailbox.getMailboxId())));
    }

    @Override
    public Publisher<Void> unsubscribeReactive(MailboxPath mailbox, MailboxSession session) {
        try {
            SubscriptionMapper mapper = mapperFactory.getSubscriptionMapper(session);
            Subscription oldSubscription = new Subscription(session.getUser(), mailbox.asEscapedString());
            if (storeRightManager.isSubscribedByDefault(mailbox, session)) {
                // Unsubscribing stores the opt-out
                return mapper.executeReactive(mapper.saveReactive(oldSubscription))
                    .then(dispatchUnSubscribedEvent(session, mailbox));
            }
            Optional<Subscription> legacyOldSubscription = Optional.of(new Subscription(session.getUser(), mailbox.getName()))
                .filter(any -> mailbox.belongsTo(session));
            return mapper.executeReactive(mapper.deleteReactive(oldSubscription))
                .then(legacyOldSubscription
                    .map(subscription -> mapper.executeReactive(mapper.deleteReactive(subscription)))
                    .orElse(Mono.empty()))
                .then(dispatchUnSubscribedEvent(session, mailbox));
        } catch (SubscriptionException e) {
            return Mono.error(e);
        }
    }

    @Override
    public Collection<MailboxPath> subscriptions(MailboxSession session) throws SubscriptionException {
        List<MailboxQuery.UserBound> defaultQueries = storeRightManager.subscribedByDefault(session);
        if (defaultQueries.isEmpty()) {
            return storedSubscriptions(session);
        }
        return withDefaultSubscriptions(storedSubscriptions(session), defaultQueries, session)
            .collect(Collectors.toCollection(() -> new HashSet<MailboxPath>(INITIAL_SIZE)))
            .block();
    }

    private Set<MailboxPath> storedSubscriptions(MailboxSession session) throws SubscriptionException {
        return mapperFactory.getSubscriptionMapper(session)
            .findSubscriptionsForUser(session.getUser())
            .stream()
            .map(Subscription::getMailbox)
            .map(s -> MailboxPath.parseEscaped(s).orElse(MailboxPath.forUser(session.getUser(), s)))
            .collect(Collectors.toCollection(() -> new HashSet<>(INITIAL_SIZE)));
    }

    @Override
    public Publisher<MailboxPath> subscriptionsReactive(MailboxSession session) throws SubscriptionException {
        Flux<MailboxPath> storedSubscriptions = mapperFactory.getSubscriptionMapper(session)
            .findSubscriptionsForUserReactive(session.getUser())
            .map(Subscription::getMailbox)
            .map(s -> MailboxPath.parseEscaped(s).orElse(MailboxPath.forUser(session.getUser(), s)));

        List<MailboxQuery.UserBound> defaultQueries = storeRightManager.subscribedByDefault(session);
        if (defaultQueries.isEmpty()) {
            return storedSubscriptions;
        }
        return storedSubscriptions.collect(ImmutableSet.toImmutableSet())
            .flatMapMany(stored -> withDefaultSubscriptions(stored, defaultQueries, session));
    }

    // The stored entries the default queries do not cover are the ordinary subscriptions. The other ones are opt-outs: the
    // user is subscribed to every mailbox these queries find that they can see, but those. An opt-out left by a mailbox
    // deleted since matches no mailbox: it adds nothing.
    private Flux<MailboxPath> withDefaultSubscriptions(Set<MailboxPath> stored, List<MailboxQuery.UserBound> defaultQueries, MailboxSession session) {
        Flux<MailboxPath> defaultSubscriptions = Flux.fromIterable(defaultQueries)
            .concatMap(mailboxSessionMapperFactory.getMailboxMapper(session)::findMailboxWithPathLike)
            .filter(mailbox -> storeRightManager.hasRight(mailbox, MailboxACL.Right.Lookup, session))
            .map(Mailbox::generateAssociatedPath)
            .filter(path -> !stored.contains(path));

        return Flux.concat(
                Flux.fromIterable(stored).filter(path -> !isCovered(path, defaultQueries)),
                defaultSubscriptions)
            .distinct();
    }

    @Override
    public boolean isSubscribedByDefault(MailboxSession session, MailboxPath mailbox) {
        return storeRightManager.isSubscribedByDefault(mailbox, session);
    }

    private static boolean isCovered(MailboxPath path, List<MailboxQuery.UserBound> defaultQueries) {
        return defaultQueries.stream().anyMatch(query -> query.isPathMatch(path));
    }

    @Override
    public void unsubscribe(MailboxSession session, MailboxPath mailbox) throws SubscriptionException {
        SubscriptionMapper mapper = mapperFactory.getSubscriptionMapper(session);
        try {
            if (storeRightManager.isSubscribedByDefault(mailbox, session)) {
                // Unsubscribing stores the opt-out
                mapper.execute(Mapper.toTransaction(() -> mapper.save(new Subscription(session.getUser(), mailbox.asEscapedString()))));
            } else {
                mapper.execute(Mapper.toTransaction(() -> mapper.delete(new Subscription(session.getUser(), mailbox.asEscapedString()))));
                if (mailbox.belongsTo(session)) {
                    // Legacy purposes, remove subscriptions created prior to the MailboxPath migration. Noops for those created after.
                    mapper.execute(Mapper.toTransaction(() -> mapper.delete(new Subscription(session.getUser(), mailbox.getName()))));
                }
            }
        } catch (MailboxException e) {
            throw new SubscriptionException(e);
        }
        dispatchUnSubscribedEvent(session, mailbox).block();
    }

    private boolean isVisible(MailboxSession session, Mailbox mailbox) {
        if (mailbox.generateAssociatedPath().belongsTo(session)) {
            return true;
        }
        // The effective rights, as the store resolves them: anyone, authenticated and the implicit rights count too
        return storeRightManager.hasRight(mailbox, MailboxACL.Right.Lookup, session);
    }

    private Mono<Void> dispatchUnSubscribedEvent(MailboxSession session, MailboxPath mailboxPath) {
        return mailboxSessionMapperFactory.getMailboxMapper(session)
            .findMailboxByPath(mailboxPath)
            .filter(mailbox -> isVisible(session, mailbox))
            .flatMap(mailbox -> eventBus.dispatch(EventFactory.mailboxUnSubscribed()
                    .randomEventId()
                    .mailboxSession(session)
                    .mailbox(mailbox)
                    .build(),
                new MailboxIdRegistrationKey(mailbox.getMailboxId())));
    }

    @Override
    public void endProcessingRequest(MailboxSession session) {
        if (mapperFactory instanceof RequestAware) {
            ((RequestAware)mapperFactory).endProcessingRequest(session);
        }
    }

    @Override
    public void startProcessingRequest(MailboxSession session) {
        // Do nothing        
    }
}
