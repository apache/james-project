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

package org.apache.james.adapter.mailbox;

import java.util.Optional;

import jakarta.inject.Inject;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.SubscriptionManager;
import org.apache.james.mailbox.exception.SubscriptionException;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.store.StoreMailboxManager;
import org.apache.james.mailbox.store.mail.MailboxMapper;
import org.apache.james.mailbox.store.user.SubscriptionMapper;
import org.apache.james.mailbox.store.user.model.Subscription;
import org.apache.james.user.api.UsernameChangeTaskStep;
import org.apache.james.util.ReactorUtils;
import org.reactivestreams.Publisher;

import com.github.fge.lambdas.Throwing;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class ACLUsernameChangeTaskStep implements UsernameChangeTaskStep {
    private final StoreMailboxManager mailboxManager;
    private final SubscriptionManager subscriptionManager;

    @Inject
    public ACLUsernameChangeTaskStep(StoreMailboxManager mailboxManager, SubscriptionManager subscriptionManager) {
        this.mailboxManager = mailboxManager;
        this.subscriptionManager = subscriptionManager;
    }

    @Override
    public StepName name() {
        return new StepName("ACLUsernameChangeTaskStep");
    }

    @Override
    public int priority() {
        return 3;
    }

    @Override
    public Publisher<Void> changeUsername(Username oldUsername, Username newUsername) {
        MailboxSession oldSession = mailboxManager.createSystemSession(oldUsername);
        MailboxSession newSession = mailboxManager.createSystemSession(newUsername);
        // Every right is looked up: a right without Lookup still grants access
        MailboxMapper mailboxMapper = mailboxManager.getMapperFactory().getMailboxMapper(oldSession);
        return Flux.fromArray(MailboxACL.Right.values())
            .concatMap(right -> mailboxMapper.findNonPersonalMailboxes(oldUsername, right))
            // A mailbox can only deny rights to the user
            .concatWith(mailboxMapper.findNonPersonalMailboxesDenyingRights(oldUsername))
            .distinct(Mailbox::getMailboxId)
            .filter(mailbox -> !mailbox.getUser().equals(oldUsername))
            .concatMap(mailbox -> migrateACLs(oldUsername, newUsername, mailbox))
            .then(updateSubscriptionsOnDeletedMailboxes(oldUsername, oldSession, newSession))
            .doFinally(any -> mailboxManager.endProcessingRequest(oldSession))
            .doFinally(any -> mailboxManager.endProcessingRequest(newSession));
    }

    private Mono<Void> updateSubscriptionsOnDeletedMailboxes(Username oldUsername, MailboxSession oldSession, MailboxSession newSession) {
        try {
            return Flux.from(subscriptionManager.subscriptionsReactive(oldSession))
                .filter(subscription -> !subscription.getUser().equals(oldUsername))
                // Nothing to carry over, and unsubscribing would hide them
                .filter(subscription -> !subscriptionManager.isSubscribedByDefault(oldSession, subscription))
                .concatMap(subscription -> Mono.from(subscriptionManager.subscribeReactive(subscription, newSession))
                    .then(Mono.from(subscriptionManager.unsubscribeReactive(subscription, oldSession))))
                .then(moveHiddenMailboxes(oldSession, newSession));
        } catch (SubscriptionException e) {
            return Mono.error(e);
        }
    }

    // Where the user is subscribed by default, a stored subscription records that the user hid the mailbox (see
    // SubscriptionManager#isSubscribedByDefault): the new username hides it too, and the old one keeps nothing that a
    // new account of that name would inherit. The records move as they are: unsubscribing would also hide the sub
    // mailboxes the user left visible.
    private Mono<Void> moveHiddenMailboxes(MailboxSession oldSession, MailboxSession newSession) {
        SubscriptionMapper oldSubscriptionMapper = mailboxManager.getMapperFactory().getSubscriptionMapper(oldSession);
        SubscriptionMapper newSubscriptionMapper = mailboxManager.getMapperFactory().getSubscriptionMapper(newSession);
        return oldSubscriptionMapper.findSubscriptionsForUserReactive(oldSession.getUser())
            .concatMap(subscription -> Mono.justOrEmpty(MailboxPath.parseEscaped(subscription.getMailbox()))
                .filter(path -> subscriptionManager.isSubscribedByDefault(oldSession, path))
                .flatMap(hiddenPath -> hide(hiddenPath, newSession, newSubscriptionMapper)
                    .then(oldSubscriptionMapper.executeReactive(oldSubscriptionMapper.deleteReactive(subscription)))))
            .then();
    }

    private Mono<Void> hide(MailboxPath path, MailboxSession session, SubscriptionMapper subscriptionMapper) {
        if (subscriptionManager.isSubscribedByDefault(session, path)) {
            return subscriptionMapper.executeReactive(subscriptionMapper.saveReactive(new Subscription(session.getUser(), path.asEscapedString())));
        }
        return Mono.empty();
    }

    private Publisher<? extends Void> migrateACLs(Username oldUsername, Username newUsername, Mailbox mailbox) {
        MailboxSession ownerSession = mailboxManager.createSystemSession(mailbox.getUser());

        // Negative entries are migrated too, and first: a right denied to the old name must stay denied to the new one,
        // even while the positive entry is being migrated
        return Flux.just(true, false)
            .concatMap(negative -> migrateEntry(MailboxACL.EntryKey.createUserEntryKey(oldUsername, negative),
                MailboxACL.EntryKey.createUserEntryKey(newUsername, negative), mailbox, ownerSession))
            .then()
            .doFinally(any -> mailboxManager.endProcessingRequest(ownerSession));
    }

    private Mono<Void> migrateEntry(MailboxACL.EntryKey oldKey, MailboxACL.EntryKey newKey, Mailbox mailbox, MailboxSession ownerSession) {
        MailboxACL.Rfc4314Rights rights = Optional.ofNullable(mailbox.getACL().getEntries().get(oldKey))
            .orElse(MailboxACL.NO_RIGHTS);
        if (rights.isEmpty()) {
            return Mono.empty();
        }

        return Mono.fromRunnable(Throwing.runnable(() -> mailboxManager.applyRightsCommand(mailbox.getMailboxId(), MailboxACL.command().key(newKey).rights(rights).asAddition(), ownerSession)))
            .then(Mono.fromRunnable(Throwing.runnable(() -> mailboxManager.applyRightsCommand(mailbox.getMailboxId(), MailboxACL.command().key(oldKey).rights(rights).asRemoval(), ownerSession))))
            .subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER)
            .then();
    }
}
