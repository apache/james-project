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
import java.util.Set;

import jakarta.inject.Inject;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.acl.MailboxACLResolver;
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.store.mail.MailboxMapper;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

import reactor.core.publisher.Flux;

/**
 * Every {@link ImplicitRightsProvider}, as one: the union of their rights, and of the mailboxes they find.
 *
 * The personal mailboxes come first, then the shared ones, then the ones of the extensions.
 */
public class ImplicitRightsProviderAggregate implements ImplicitRightsProvider {
    public static ImplicitRightsProviderAggregate withDefaults(MailboxACLResolver aclResolver, ImplicitRightsProvider... extensions) {
        return new ImplicitRightsProviderAggregate(new PersonalImplicitRightsProvider(aclResolver),
            new SharedImplicitRightsProvider(aclResolver),
            ImmutableSet.copyOf(extensions));
    }

    private final List<ImplicitRightsProvider> providers;

    @Inject
    public ImplicitRightsProviderAggregate(PersonalImplicitRightsProvider personal,
                                           SharedImplicitRightsProvider shared,
                                           Set<ImplicitRightsProvider> extensions) {
        this.providers = ImmutableList.<ImplicitRightsProvider>builder()
            .add(personal)
            .add(shared)
            .addAll(extensions)
            .build();
    }

    @Override
    public Rfc4314Rights rights(Username user, Mailbox mailbox) throws UnsupportedRightException {
        Rfc4314Rights rights = MailboxACL.NO_RIGHTS;
        for (ImplicitRightsProvider provider : providers) {
            rights = rights.union(provider.rights(user, mailbox));
        }
        return rights;
    }

    @Override
    public Flux<Mailbox> findMailboxes(MailboxMapper mailboxMapper, MailboxQuery query, Right right, MailboxSession session) {
        return Flux.fromIterable(providers)
            .concatMap(provider -> provider.findMailboxes(mailboxMapper, query, right, session))
            .distinct(Mailbox::getMailboxId);
    }

    @Override
    public List<MailboxQuery.UserBound> subscribedByDefault(Username user) {
        return providers.stream()
            .flatMap(provider -> provider.subscribedByDefault(user).stream())
            .collect(ImmutableList.toImmutableList());
    }
}
