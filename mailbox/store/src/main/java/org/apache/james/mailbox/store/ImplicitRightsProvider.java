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
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.store.mail.MailboxMapper;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;

/**
 * A reason why a user holds rights on a mailbox: owning it ({@link PersonalImplicitRightsProvider}), an entry of its ACL
 * ({@link SharedImplicitRightsProvider}), being a user of its domain ({@link DomainImplicitRightsProvider})...
 *
 * An extension adds its own way to share mailboxes by binding a provider in the injected set of ImplicitRightsProvider, on
 * top of the personal and shared ones that are always there. A user holds the rights all the providers grant.
 */
public interface ImplicitRightsProvider {
    /**
     * The rights this provider grants to the user on the mailbox.
     *
     * Called on every rights check, sometimes once per listed mailbox: it must not do any I/O.
     */
    Rfc4314Rights rights(Username user, Mailbox mailbox) throws UnsupportedRightException;

    /**
     * The mailboxes on which this provider grants the right to the user of the session. This is how they get listed and
     * searched.
     *
     * The query narrows what needs to be read, it is applied again on the result: returning more mailboxes than what it
     * matches is fine. Nothing but the mailboxes of the user are expected when {@link MailboxQuery#isPrivateMailboxes}.
     */
    Flux<Mailbox> findMailboxes(MailboxMapper mailboxMapper, MailboxQuery query, Right right, MailboxSession session);

    /**
     * Where the mailboxes the user is subscribed to by default are, without storing any subscription. None unless overridden.
     *
     * On a path these queries match, a stored subscription means that the user hid the mailbox. Thus they should only cover
     * mailboxes this provider grants rights on, in a namespace of their own: adding or removing the provider reverses the
     * meaning of the subscriptions already stored there.
     */
    default List<MailboxQuery.UserBound> subscribedByDefault(Username user) {
        return ImmutableList.of();
    }
}
