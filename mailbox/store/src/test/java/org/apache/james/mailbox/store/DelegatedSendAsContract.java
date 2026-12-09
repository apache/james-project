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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.apache.james.core.Username;
import org.apache.james.mailbox.DelegatedSendAs;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.EntryKey;
import org.apache.james.mailbox.model.MailboxAnnotation;
import org.apache.james.mailbox.model.MailboxAnnotationKey;
import org.apache.james.mailbox.model.MailboxPath;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

public interface DelegatedSendAsContract {
    Username DELEGATOR = Username.of("alice@domain.tld");
    Username DELEGATEE = Username.of("bob@domain.tld");
    Username OTHER_DELEGATEE = Username.of("cedric@domain.tld");
    MailboxPath INBOX = MailboxPath.inbox(DELEGATOR);

    StoreMailboxManager mailboxManager();

    default DelegatedSendAs testee() {
        return new DelegatedSendAsImpl(mailboxManager(), mailboxManager().getMapperFactory());
    }

    private MailboxSession session() {
        return mailboxManager().createSystemSession(DELEGATOR);
    }

    private void createInbox() throws Exception {
        mailboxManager().createMailbox(INBOX, session());
    }

    private MailboxACL inboxAcl() throws Exception {
        return mailboxManager().listRights(INBOX, session());
    }

    private void applyRights(EntryKey key, String rights) throws Exception {
        mailboxManager().applyRightsCommand(INBOX, MailboxACL.command().key(key)
            .rights(MailboxACL.Rfc4314Rights.fromSerializedRfc4314Rights(rights)).asAddition(), session());
    }

    private List<MailboxAnnotation> annotations() throws Exception {
        return mailboxManager().getAllAnnotations(INBOX, session());
    }

    private boolean canSendAs(Username delegatee) {
        return testee().canSendAs(DELEGATOR, delegatee).block();
    }

    @Test
    default void canSendAsShouldBeTrueByDefault() throws Exception {
        createInbox();

        assertThat(canSendAs(DELEGATEE)).isTrue();
    }

    @Test
    default void canSendAsShouldBeTrueWhenNoInbox() {
        assertThat(canSendAs(DELEGATEE)).isTrue();
    }

    @Test
    default void canSendAsShouldBeFalseWhenRestricted() throws Exception {
        createInbox();

        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();

        assertThat(canSendAs(DELEGATEE)).isFalse();
    }

    @Test
    default void renamingTheInboxShouldKeepTheRestriction() throws Exception {
        createInbox();
        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();

        mailboxManager().renameMailbox(INBOX, MailboxPath.forUser(DELEGATOR, "renamed"), session());

        assertThat(canSendAs(DELEGATEE)).isFalse();
        assertThat(annotations())
            .containsOnly(MailboxAnnotation.newInstance(DelegatedSendAsImpl.restrictionKey(DELEGATEE), DELEGATEE.asString()));
        assertThat(mailboxManager().getAllAnnotations(MailboxPath.forUser(DELEGATOR, "renamed"), session())).isEmpty();
    }

    @Test
    default void renamingTheInboxIntoAMailboxSharedByAnotherUserShouldKeepTheRestriction() throws Exception {
        createInbox();
        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();
        MailboxSession delegateeSession = mailboxManager().createSystemSession(DELEGATEE);
        MailboxPath shared = MailboxPath.forUser(DELEGATEE, "shared");
        mailboxManager().createMailbox(shared, delegateeSession);
        mailboxManager().applyRightsCommand(shared, MailboxACL.command().forUser(DELEGATOR)
            .rights(MailboxACL.Rfc4314Rights.fromSerializedRfc4314Rights("lrk")).asAddition(), delegateeSession);

        mailboxManager().renameMailbox(INBOX, MailboxPath.forUser(DELEGATEE, "shared.inbox"), session());

        assertThat(canSendAs(DELEGATEE)).isFalse();
    }

    @Test
    default void renamingTheInboxShouldKeepOtherAnnotationsOnTheRenamedMailbox() throws Exception {
        createInbox();
        MailboxAnnotation comment = MailboxAnnotation.newInstance(new MailboxAnnotationKey("/private/comment"), "any");
        mailboxManager().updateAnnotations(INBOX, session(), List.of(comment));
        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();

        mailboxManager().renameMailbox(INBOX, MailboxPath.forUser(DELEGATOR, "renamed"), session());

        assertThat(mailboxManager().getAllAnnotations(MailboxPath.forUser(DELEGATOR, "renamed"), session())).containsOnly(comment);
    }

    @Test
    default void renamingAnUnrestrictedInboxShouldNotCreateAnInbox() throws Exception {
        createInbox();

        mailboxManager().renameMailbox(INBOX, MailboxPath.forUser(DELEGATOR, "renamed"), session());

        assertThat(Mono.from(mailboxManager().mailboxExists(INBOX, session())).block()).isFalse();
    }

    @Test
    default void restrictingShouldBeIdempotent() throws Exception {
        createInbox();

        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();
        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();

        assertThat(canSendAs(DELEGATEE)).isFalse();
    }

    @Test
    default void restrictingShouldBeRecordedAsAPrivateAnnotationOfTheInbox() throws Exception {
        createInbox();

        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();

        assertThat(annotations())
            .containsOnly(MailboxAnnotation.newInstance(DelegatedSendAsImpl.restrictionKey(DELEGATEE), DELEGATEE.asString()));
    }

    @Test
    default void liftingShouldRemoveTheAnnotation() throws Exception {
        createInbox();
        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();

        testee().setSendAs(DELEGATOR, DELEGATEE, true).block();

        assertThat(annotations()).isEmpty();
    }

    @Test
    default void restrictionKeysShouldBeReadOnly() {
        assertThat(DelegatedSendAsImpl.READ_ONLY_ANNOTATIONS.isReadOnly(DelegatedSendAsImpl.restrictionKey(DELEGATEE))).isTrue();
        assertThat(DelegatedSendAsImpl.READ_ONLY_ANNOTATIONS.isReadOnly(new MailboxAnnotationKey("/private/comment"))).isFalse();
    }

    @Test
    default void settingSendAsShouldNotAlterTheAcl() throws Exception {
        createInbox();
        applyRights(EntryKey.createUserEntryKey(DELEGATEE), "lrp");
        MailboxACL before = inboxAcl();

        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();
        testee().setSendAs(DELEGATOR, DELEGATEE, true).block();

        assertThat(inboxAcl()).isEqualTo(before);
    }

    @Test
    default void canSendAsShouldIgnoreTheAcl() throws Exception {
        createInbox();
        applyRights(EntryKey.createUserEntryKey(DELEGATEE, true), "p");

        assertThat(canSendAs(DELEGATEE)).isTrue();
    }

    @Test
    default void restrictingShouldNotAffectOtherDelegatees() throws Exception {
        createInbox();

        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();

        assertThat(canSendAs(OTHER_DELEGATEE)).isTrue();
    }

    @Test
    default void liftingShouldRestoreSendAs() throws Exception {
        createInbox();
        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();

        testee().setSendAs(DELEGATOR, DELEGATEE, true).block();

        assertThat(canSendAs(DELEGATEE)).isTrue();
    }

    @Test
    default void liftingShouldBeANoopWhenNotRestricted() throws Exception {
        createInbox();

        testee().setSendAs(DELEGATOR, DELEGATEE, true).block();

        assertThat(canSendAs(DELEGATEE)).isTrue();
        assertThat(annotations()).isEmpty();
    }

    @Test
    default void restrictingShouldCreateTheInboxWhenMissing() throws Exception {
        testee().setSendAs(DELEGATOR, DELEGATEE, false).block();

        assertThat(Mono.from(mailboxManager().mailboxExists(INBOX, session())).block()).isTrue();
        assertThat(canSendAs(DELEGATEE)).isFalse();
    }

    @Test
    default void liftingShouldNotCreateTheInboxWhenMissing() throws Exception {
        testee().setSendAs(DELEGATOR, DELEGATEE, true).block();

        assertThat(Mono.from(mailboxManager().mailboxExists(INBOX, session())).block()).isFalse();
        assertThat(canSendAs(DELEGATEE)).isTrue();
    }
}
