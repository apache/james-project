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

import java.util.List;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.store.mail.MailboxMapper;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;

/**
 * The mailboxes a domain shares with all its users: the ones a given user of each domain owns, in a dedicated namespace.
 *
 * Every user of the domain holds the same rights there, without any ACL entry, and is subscribed to them by default.
 * The ACL of such a mailbox can add to these rights, not remove from them: a negative entry only applies to the rights
 * the ACL grants.
 *
 * Not used by default. An extension binds one for each namespace it shares that way:
 *
 * <pre>
 * Multibinder.newSetBinder(binder(), ImplicitRightsProvider.class)
 *     .addBinding()
 *     .toInstance(new DomainImplicitRightsProvider("#Shared", "shared", new Rfc4314Rights(Right.Lookup, Right.Read)));
 * </pre>
 *
 * IMAP also needs a PathConverter that knows the namespace: with the default one, the mailboxes are listed but can not be
 * opened by name.
 */
public class DomainImplicitRightsProvider implements ImplicitRightsProvider {
    private final String namespace;
    private final String ownerLocalPart;
    private final Rfc4314Rights rights;

    public DomainImplicitRightsProvider(String namespace, String ownerLocalPart, Rfc4314Rights rights) {
        this.namespace = namespace;
        this.ownerLocalPart = ownerLocalPart;
        this.rights = rights;
    }

    @Override
    public Rfc4314Rights rights(Username user, Mailbox mailbox) {
        // The owner matters: any user can create mailboxes of their own in any namespace
        if (namespace.equals(mailbox.getNamespace()) && isOwnerInTheDomainOf(user, mailbox.getUser())) {
            return rights;
        }
        return MailboxACL.NO_RIGHTS;
    }

    private boolean isOwnerInTheDomainOf(Username user, Username mailboxOwner) {
        return user.getDomainPart()
            .map(domain -> Username.fromLocalPartWithDomain(ownerLocalPart, domain))
            .filter(mailboxOwner::equals)
            .isPresent();
    }

    @Override
    public Flux<Mailbox> findMailboxes(MailboxMapper mailboxMapper, MailboxQuery query, Right right, MailboxSession session) {
        if (!rights.contains(right)) {
            return Flux.empty();
        }
        return Flux.fromIterable(sharedMailboxes(session.getUser()))
            .filter(sharedMailboxes -> mayMatch(query, sharedMailboxes))
            .concatMap(mailboxMapper::findMailboxWithPathLike);
    }

    private boolean mayMatch(MailboxQuery query, MailboxQuery.UserBound sharedMailboxes) {
        return query.getNamespace().map(sharedMailboxes.getFixedNamespace()::equals).orElse(true)
            && query.getUser().map(sharedMailboxes.getFixedUser()::equals).orElse(true);
    }

    @Override
    public List<MailboxQuery.UserBound> subscribedByDefault(Username user) {
        return sharedMailboxes(user);
    }

    private List<MailboxQuery.UserBound> sharedMailboxes(Username user) {
        return user.getDomainPart()
            .map(domain -> MailboxQuery.builder()
                .namespace(namespace)
                .username(Username.fromLocalPartWithDomain(ownerLocalPart, domain))
                .matchesAllMailboxNames()
                .build()
                .asUserBound())
            .stream()
            .collect(ImmutableList.toImmutableList());
    }
}
