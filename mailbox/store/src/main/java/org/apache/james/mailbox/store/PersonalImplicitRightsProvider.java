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

import reactor.core.publisher.Flux;

/**
 * The mailboxes a user owns.
 *
 * The owner holds every right, minus the ones a negative entry of the ACL removes. Their mailboxes are found whatever
 * these negative entries are.
 */
public class PersonalImplicitRightsProvider implements ImplicitRightsProvider {
    private final MailboxACLResolver aclResolver;

    @Inject
    public PersonalImplicitRightsProvider(MailboxACLResolver aclResolver) {
        this.aclResolver = aclResolver;
    }

    @Override
    public Rfc4314Rights rights(Username user, Mailbox mailbox) throws UnsupportedRightException {
        if (user.equals(mailbox.getUser())) {
            return aclResolver.resolveRights(user, mailbox.getACL(), mailbox.getUser());
        }
        return MailboxACL.NO_RIGHTS;
    }

    @Override
    public Flux<Mailbox> findMailboxes(MailboxMapper mailboxMapper, MailboxQuery query, Right right, MailboxSession session) {
        if (query.isPrivateMailboxes(session)
            || query.getNamespace().isEmpty() && query.getUser().isEmpty()) {
            return mailboxMapper.findMailboxWithPathLike(StoreMailboxManager.toSingleUserQuery(query, session));
        }
        return Flux.empty();
    }
}
