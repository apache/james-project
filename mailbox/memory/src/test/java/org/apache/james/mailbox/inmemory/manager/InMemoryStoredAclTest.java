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

package org.apache.james.mailbox.inmemory.manager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.exception.DifferentDomainException;
import org.apache.james.mailbox.inmemory.InMemoryMailboxManager;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.EntryKey;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.store.mail.MailboxMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ACL entries written before the rules on new grants (no cross-domain sharing, only Post for anyone and
 * authenticated) must keep working.
 */
class InMemoryStoredAclTest {
    private static final Username ALICE = Username.of("alice@domain.org");
    private static final MailboxPath PARENT = MailboxPath.forUser(ALICE, "parent");
    private static final EntryKey OTHER_DOMAIN_KEY = EntryKey.createUserEntryKey(Username.of("bob@other.org"));
    private static final Rfc4314Rights LOOKUP_READ = new Rfc4314Rights(Right.Lookup, Right.Read);

    private InMemoryMailboxManager mailboxManager;
    private MailboxSession aliceSession;
    private MailboxId parentId;

    @BeforeEach
    void setUp() throws Exception {
        mailboxManager = InMemoryIntegrationResources.defaultResources().getMailboxManager();
        aliceSession = mailboxManager.createSystemSession(ALICE);
        parentId = mailboxManager.createMailbox(PARENT, aliceSession).get();
        MailboxMapper mapper = mailboxManager.getMapperFactory().getMailboxMapper(aliceSession);
        MailboxACL storedAcl = new MailboxACL(
            new MailboxACL.Entry(MailboxACL.ANYONE_KEY, LOOKUP_READ),
            new MailboxACL.Entry(OTHER_DOMAIN_KEY, LOOKUP_READ));
        mapper.findMailboxById(parentId)
            .flatMap(mailbox -> mapper.setACL(mailbox, storedAcl))
            .block();
    }

    @Test
    void childCreationShouldInheritStoredEntries() throws Exception {
        MailboxPath child = MailboxPath.forUser(ALICE, "parent.child");

        mailboxManager.createMailbox(child, aliceSession);

        assertThat(mailboxManager.listRights(child, aliceSession).getEntries())
            .containsEntry(MailboxACL.ANYONE_KEY, LOOKUP_READ)
            .containsEntry(OTHER_DOMAIN_KEY, LOOKUP_READ);
    }

    @Test
    void deletingAStoredCrossDomainEntryShouldBeAllowed() throws Exception {
        mailboxManager.applyRightsCommand(PARENT, MailboxACL.command().key(OTHER_DOMAIN_KEY).noRights().asReplacement(), aliceSession);

        assertThat(mailboxManager.listRights(PARENT, aliceSession).getEntries())
            .doesNotContainKey(OTHER_DOMAIN_KEY);
    }

    @Test
    void removingRightsFromAStoredCrossDomainEntryShouldBeAllowed() throws Exception {
        mailboxManager.applyRightsCommand(PARENT, MailboxACL.command().key(OTHER_DOMAIN_KEY).rights(Right.Read).asRemoval(), aliceSession);

        assertThat(mailboxManager.listRights(PARENT, aliceSession).getEntries())
            .containsEntry(OTHER_DOMAIN_KEY, new Rfc4314Rights(Right.Lookup));
    }

    @Test
    void resettingTheAclShouldKeepStoredEntries() throws Exception {
        EntryKey carol = EntryKey.createUserEntryKey(Username.of("carol@domain.org"));
        MailboxACL newAcl = new MailboxACL(
            new MailboxACL.Entry(MailboxACL.ANYONE_KEY, LOOKUP_READ),
            new MailboxACL.Entry(OTHER_DOMAIN_KEY, LOOKUP_READ),
            new MailboxACL.Entry(carol, LOOKUP_READ));

        mailboxManager.setRights(PARENT, newAcl, aliceSession);

        assertThat(mailboxManager.listRights(PARENT, aliceSession).getEntries())
            .containsEntry(MailboxACL.ANYONE_KEY, LOOKUP_READ)
            .containsEntry(OTHER_DOMAIN_KEY, LOOKUP_READ)
            .containsEntry(carol, LOOKUP_READ);
    }

    @Test
    void narrowingAStoredCrossDomainEntryShouldBeAllowed() throws Exception {
        mailboxManager.applyRightsCommand(PARENT, MailboxACL.command().key(OTHER_DOMAIN_KEY).rights(Right.Lookup).asReplacement(), aliceSession);

        assertThat(mailboxManager.listRights(PARENT, aliceSession).getEntries())
            .containsEntry(OTHER_DOMAIN_KEY, new Rfc4314Rights(Right.Lookup));
    }

    @Test
    void growingAStoredCrossDomainEntryShouldBeRefused() {
        assertThatThrownBy(() -> mailboxManager.applyRightsCommand(PARENT,
                MailboxACL.command().key(OTHER_DOMAIN_KEY).rights(Right.Lookup, Right.Read, Right.Write).asReplacement(), aliceSession))
            .isInstanceOf(DifferentDomainException.class);
    }

    @Test
    void growingAStoredAnyoneEntryShouldBeRefused() {
        assertThatThrownBy(() -> mailboxManager.applyRightsCommand(PARENT,
                MailboxACL.command().key(MailboxACL.ANYONE_KEY).rights(Right.Insert).asAddition(), aliceSession))
            .isInstanceOf(DifferentDomainException.class);
    }

    @Test
    void restoreRightsShouldGiveBackAStoredAnyoneEntry() throws Exception {
        mailboxManager.applyRightsCommand(PARENT, MailboxACL.command().key(MailboxACL.ANYONE_KEY).noRights().asReplacement(), aliceSession);

        mailboxManager.restoreRights(parentId, MailboxACL.command().key(MailboxACL.ANYONE_KEY).rights(LOOKUP_READ).asReplacement(), aliceSession);

        assertThat(mailboxManager.listRights(PARENT, aliceSession).getEntries())
            .containsEntry(MailboxACL.ANYONE_KEY, LOOKUP_READ);
    }
}
