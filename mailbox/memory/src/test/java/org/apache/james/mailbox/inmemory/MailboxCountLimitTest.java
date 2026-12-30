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
package org.apache.james.mailbox.inmemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxCountLimit;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MailboxSessionUtil;
import org.apache.james.mailbox.exception.TooManyMailboxesException;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MailboxCountLimitTest {
    private static final Username BOB = Username.of("bob");
    private static final Username ALICE = Username.of("alice");

    private InMemoryMailboxManager mailboxManager;
    private MailboxSession bobSession;

    @BeforeEach
    void setUp() {
        mailboxManager = InMemoryIntegrationResources.defaultResources().getMailboxManager();
        mailboxManager.setMailboxCountLimit(new MailboxCountLimit(3));
        bobSession = MailboxSessionUtil.create(BOB);
    }

    @Test
    void createShouldBeRefusedAboveTheLimit() throws Exception {
        create("a", "b", "c");

        assertThatThrownBy(() -> create("d")).isInstanceOf(TooManyMailboxesException.class);
        assertThat(mailboxManager.list(bobSession)).hasSize(3);
    }

    @Test
    void createShouldCountTheMissingParents() throws Exception {
        create("a");

        assertThatThrownBy(() -> create("b.c.d")).isInstanceOf(TooManyMailboxesException.class);
        assertThatCode(() -> create("a.b.c")).doesNotThrowAnyException();
        assertThat(mailboxManager.list(bobSession)).hasSize(3);
    }

    @Test
    void inboxShouldAlwaysBeCreated() throws Exception {
        create("a", "b", "c");

        assertThatCode(() -> create("INBOX")).doesNotThrowAnyException();
    }

    @Test
    void createShouldBeAcceptedAfterADeletion() throws Exception {
        create("a", "b", "c");
        assertThatThrownBy(() -> create("d")).isInstanceOf(TooManyMailboxesException.class);

        mailboxManager.deleteMailbox(path("a"), bobSession);

        assertThatCode(() -> create("d")).doesNotThrowAnyException();
    }

    @Test
    void theLimitShouldNotApplyToTheServer() throws Exception {
        create("a", "b", "c");

        assertThatCode(() -> mailboxManager.createMailbox(path("d"), mailboxManager.createSystemSession(BOB)))
            .doesNotThrowAnyException();
    }

    @Test
    void theLimitShouldBeDisabledWhenUnlimited() {
        mailboxManager.setMailboxCountLimit(new MailboxCountLimit(MailboxCountLimit.UNLIMITED));

        assertThatCode(() -> create("a", "b", "c", "d")).doesNotThrowAnyException();
    }

    @Test
    void theMailboxesOfOtherUsersShouldNotCount() throws Exception {
        create("a", "b", "c");

        assertThatCode(() -> mailboxManager.createMailbox(MailboxPath.forUser(ALICE, "a"), MailboxSessionUtil.create(ALICE)))
            .doesNotThrowAnyException();
    }

    @Test
    void renameShouldBeAcceptedAtTheLimit() throws Exception {
        create("a", "b", "c");

        assertThatCode(() -> mailboxManager.renameMailbox(path("a"), path("b.a"), bobSession)).doesNotThrowAnyException();
    }

    @Test
    void renameShouldNotCreateParentsAboveTheLimit() throws Exception {
        create("a", "b", "c");

        assertThatThrownBy(() -> mailboxManager.renameMailbox(path("a"), path("missing.a"), bobSession))
            .isInstanceOf(TooManyMailboxesException.class);
        assertThat(mailboxManager.list(bobSession)).containsOnly(path("a"), path("b"), path("c"));
    }

    @Test
    void renamingInboxShouldBeRefusedAboveTheLimit() throws Exception {
        create("INBOX", "b", "c");

        assertThatThrownBy(() -> mailboxManager.renameMailbox(MailboxPath.inbox(BOB), path("d"), bobSession))
            .isInstanceOf(TooManyMailboxesException.class);
    }

    @Test
    void movingMailboxesToAnotherAccountShouldCountThere() throws Exception {
        MailboxSession aliceSession = MailboxSessionUtil.create(ALICE);
        MailboxPath shared = MailboxPath.forUser(ALICE, "shared");
        mailboxManager.createMailbox(shared, aliceSession);
        mailboxManager.createMailbox(MailboxPath.forUser(ALICE, "other"), aliceSession);
        mailboxManager.applyRightsCommand(shared, MailboxACL.command().forUser(BOB)
            .rights(MailboxACL.Right.Lookup, MailboxACL.Right.CreateMailbox).asAddition(), aliceSession);
        create("a", "a.b");

        assertThatThrownBy(() -> mailboxManager.renameMailbox(path("a"), MailboxPath.forUser(ALICE, "shared.a"), bobSession))
            .isInstanceOf(TooManyMailboxesException.class);
    }

    private void create(String... names) throws Exception {
        for (String name : names) {
            mailboxManager.createMailbox(path(name), bobSession);
        }
    }

    private MailboxPath path(String name) {
        return MailboxPath.forUser(BOB, name);
    }
}
