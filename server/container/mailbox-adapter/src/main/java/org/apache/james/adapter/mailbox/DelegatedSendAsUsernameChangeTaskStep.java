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

import jakarta.inject.Inject;

import org.apache.james.core.Username;
import org.apache.james.mailbox.DelegatedSendAs;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.user.api.DelegationStore;
import org.apache.james.user.api.UsernameChangeTaskStep;
import org.reactivestreams.Publisher;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Migrates the restrictions to sending on behalf (see {@link DelegatedSendAs}) of a renamed user.
 *
 * <p>Runs before the delegations and the mailboxes are migrated, while they still name the old user.</p>
 */
public class DelegatedSendAsUsernameChangeTaskStep implements UsernameChangeTaskStep {
    private final DelegationStore delegationStore;
    private final DelegatedSendAs delegatedSendAs;
    private final MailboxManager mailboxManager;

    @Inject
    public DelegatedSendAsUsernameChangeTaskStep(DelegationStore delegationStore, DelegatedSendAs delegatedSendAs, MailboxManager mailboxManager) {
        this.delegationStore = delegationStore;
        this.delegatedSendAs = delegatedSendAs;
        this.mailboxManager = mailboxManager;
    }

    @Override
    public StepName name() {
        return new StepName("DelegatedSendAsUsernameChangeTaskStep");
    }

    @Override
    public int priority() {
        return 0;
    }

    @Override
    public Publisher<Void> changeUsername(Username oldUsername, Username newUsername) {
        return migrateAsDelegatee(oldUsername, newUsername)
            .then(migrateAsDelegator(oldUsername, newUsername));
    }

    // A restriction names its delegatee, on the INBOX of the delegator
    private Mono<Void> migrateAsDelegatee(Username oldUsername, Username newUsername) {
        return Flux.from(delegationStore.delegatedUsers(oldUsername))
            .concatMap(delegator -> isRestricted(delegator, oldUsername)
                .flatMap(restricted -> Mono.from(delegatedSendAs.setSendAs(delegator, newUsername, false))
                    .then(Mono.from(delegatedSendAs.setSendAs(delegator, oldUsername, true)))))
            .then();
    }

    // The INBOX of the delegator, and its restrictions, is renamed with the other mailboxes, unless the new user already
    // has an INBOX: its messages are then moved, its restrictions are copied here
    private Mono<Void> migrateAsDelegator(Username oldUsername, Username newUsername) {
        return Mono.from(mailboxManager.mailboxExists(MailboxPath.inbox(newUsername), mailboxManager.createSystemSession(newUsername)))
            .filter(exists -> exists)
            .flatMapMany(exists -> Flux.from(delegationStore.authorizedUsers(oldUsername)))
            .concatMap(delegatee -> isRestricted(oldUsername, delegatee)
                .flatMap(restricted -> Mono.from(delegatedSendAs.setSendAs(newUsername, delegatee, false))))
            .then();
    }

    private Mono<Boolean> isRestricted(Username delegator, Username delegatee) {
        return Mono.from(delegatedSendAs.canSendAs(delegator, delegatee))
            .filter(canSendAs -> !canSendAs);
    }
}
