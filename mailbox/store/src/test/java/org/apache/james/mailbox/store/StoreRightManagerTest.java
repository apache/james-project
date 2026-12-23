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

import static org.apache.james.mailbox.fixture.MailboxFixture.ALICE;
import static org.apache.james.mailbox.fixture.MailboxFixture.BOB;
import static org.apache.james.mailbox.fixture.MailboxFixture.CEDRIC;
import static org.apache.james.mailbox.fixture.MailboxFixture.INBOX_ALICE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.mail.Flags;

import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.events.EventBus;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MailboxSessionUtil;
import org.apache.james.mailbox.acl.ACLDiff;
import org.apache.james.mailbox.acl.MailboxACLResolver;
import org.apache.james.mailbox.acl.UnionMailboxACLResolver;
import org.apache.james.mailbox.events.MailboxIdRegistrationKey;
import org.apache.james.mailbox.exception.DifferentDomainException;
import org.apache.james.mailbox.exception.InsufficientRightsException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.fixture.MailboxFixture;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.ACLCommand;
import org.apache.james.mailbox.model.MailboxACL.EntryKey;
import org.apache.james.mailbox.model.MailboxACL.Right;
import org.apache.james.mailbox.model.MailboxConstants;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.TestId;
import org.apache.james.mailbox.model.UidValidity;
import org.apache.james.mailbox.store.mail.MailboxMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import reactor.core.publisher.Mono;

class StoreRightManagerTest {

    static final MailboxId MAILBOX_ID = TestId.of(42);
    static final UidValidity UID_VALIDITY = UidValidity.of(3421L);

    StoreRightManager storeRightManager;
    MailboxSession aliceSession;
    MailboxACLResolver mailboxAclResolver;
    MailboxMapper mockedMailboxMapper;
    EventBus eventBus;

    @BeforeEach
    void setup() {
        aliceSession = MailboxSessionUtil.create(MailboxFixture.ALICE);
        MailboxSessionMapperFactory mockedMapperFactory = mock(MailboxSessionMapperFactory.class);
        mockedMailboxMapper = mock(MailboxMapper.class);
        mailboxAclResolver = new UnionMailboxACLResolver();
        eventBus = mock(EventBus.class);
        when(mockedMapperFactory.getMailboxMapper(aliceSession))
            .thenReturn(mockedMailboxMapper);

        storeRightManager = new StoreRightManager(mockedMapperFactory, mailboxAclResolver, eventBus);
    }

    @Test
    void hasRightShouldThrowMailboxNotFoundExceptionWhenMailboxDoesNotExist() {
        MailboxPath mailboxPath = MailboxPath.forUser(MailboxFixture.ALICE, "unexisting mailbox");
        when(mockedMailboxMapper.findMailboxByPath(mailboxPath))
            .thenReturn(Mono.empty());

        assertThatThrownBy(() ->
            storeRightManager.hasRight(mailboxPath, Right.Read, aliceSession))
            .isInstanceOf(MailboxNotFoundException.class);
    }

    @Test
    void hasRightShouldReturnTrueWhenTheUserOwnTheMailbox() {
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(ALICE, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);

        assertThat(storeRightManager.hasRight(mailbox, Right.Write, aliceSession))
            .isTrue();
    }

    @Test
    void hasRightShouldReturnTrueWhenTheUserDoesNotOwnTheMailboxButHaveTheCorrectRightOnIt() throws MailboxException {
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.Write)));

        assertThat(storeRightManager.hasRight(mailbox, Right.Write, aliceSession))
            .isTrue();
    }

    @Test
    void hasRightShouldReturnTrueWhenTheUserDoesNotOwnTheMailboxButHasAtLeastTheCorrectRightOnIt() throws MailboxException {
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.Write, Right.Lookup)));

        assertThat(storeRightManager.hasRight(mailbox, Right.Write, aliceSession))
            .isTrue();
    }

    @Test
    void hasRightShouldReturnFalseWhenTheUserDoesNotOwnTheMailboxAndHasNoRightOnIt() {
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);

        assertThat(storeRightManager.hasRight(mailbox, Right.Write, aliceSession))
            .isFalse();
    }

    @Test
    void isReadWriteShouldReturnTrueWhenUserHasInsertRightOnMailbox() throws Exception {
        Flags flags = new Flags();
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.Insert)));

        assertThat(storeRightManager.isReadWrite(aliceSession, mailbox, flags))
            .isTrue();
    }

    @Test
    void isReadWriteShouldReturnTrueWhenUserHasPerformExpungeRightOnMailbox() throws Exception {
        Flags flags = new Flags();
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.PerformExpunge)));

        assertThat(storeRightManager.isReadWrite(aliceSession, mailbox, flags))
            .isTrue();
    }

    @Test
    void isReadWriteShouldReturnTrueWhenUserHasDeleteMessagesRightOnMailboxAndFlagsContainDeletedFlag() throws Exception {
        Flags flags = new Flags(Flags.Flag.DELETED);
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.DeleteMessages)));

        assertThat(storeRightManager.isReadWrite(aliceSession, mailbox, flags))
            .isTrue();
    }

    @Test
    void isReadWriteShouldReturnFalseWhenUserHasDeleteMessagesRightOnMailboxButFlagsDoesNotContainDeletedFlag() throws Exception {
        Flags flags = new Flags();
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.DeleteMessages)));

        assertThat(storeRightManager.isReadWrite(aliceSession, mailbox, flags))
            .isFalse();
    }

    @Test
    void isReadWriteShouldReturnTrueWhenUserHasWriteSeenFlagRightOnMailboxAndFlagsContainSeenFlag() throws Exception {
        Flags flags = new Flags(Flags.Flag.SEEN);
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.WriteSeenFlag)));

        assertThat(storeRightManager.isReadWrite(aliceSession, mailbox, flags))
            .isTrue();
    }

    @Test
    void isReadWriteShouldReturnFalseWhenUserHasWriteSeenFlagRightOnMailboxAndFlagsDoesNotContainSeenFlag() throws Exception {
        Flags flags = new Flags();
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.WriteSeenFlag)));

        assertThat(storeRightManager.isReadWrite(aliceSession, mailbox, flags))
            .isFalse();
    }

    @Test
    void isReadWriteShouldReturnTrueWhenUserHasWriteRightOnMailboxAndFlagsContainAnsweredFlag() throws Exception {
        Flags flags = new Flags(Flags.Flag.ANSWERED);
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.Write)));

        assertThat(storeRightManager.isReadWrite(aliceSession, mailbox, flags))
            .isTrue();
    }

    @Test
    void isReadWriteShouldReturnFalseWhenUserDoesNotHaveInsertOrPerformExpungeRightOnMailboxAndNullFlag() throws Exception {
        Mailbox mailbox = new Mailbox(MailboxPath.forUser(BOB, MailboxConstants.INBOX), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.Administer)));

        assertThat(storeRightManager.isReadWrite(aliceSession, mailbox, new Flags()))
            .isFalse();
    }

    @Test
    void filteredForSessionShouldBeIdentityWhenOwner() throws UnsupportedRightException {
        MailboxACL acl = new MailboxACL()
            .apply(MailboxACL.command().rights(Right.Read, Right.Write).forUser(BOB).asAddition())
            .apply(MailboxACL.command().rights(Right.Read, Right.Write, Right.Administer).forUser(CEDRIC).asAddition());
        MailboxACL actual = storeRightManager.filteredForSession(
            new Mailbox(INBOX_ALICE, UID_VALIDITY, MAILBOX_ID), acl, aliceSession);
        assertThat(actual).isEqualTo(acl);
    }

    @Test
    void filteredForSessionShouldBeIdentityWhenAdmin() throws UnsupportedRightException {
        MailboxACL acl = new MailboxACL()
            .apply(MailboxACL.command().rights(Right.Read, Right.Write).forUser(BOB).asAddition())
            .apply(MailboxACL.command().rights(Right.Read, Right.Write, Right.Administer).forUser(CEDRIC).asAddition());
        MailboxACL actual = storeRightManager.filteredForSession(
            new Mailbox(INBOX_ALICE, UID_VALIDITY, MAILBOX_ID), acl, MailboxSessionUtil.create(CEDRIC));
        assertThat(actual).isEqualTo(acl);
    }

    @Test
    void filteredForSessionShouldContainOnlyLoggedUserWhenReadWriteAccess() throws UnsupportedRightException {
        MailboxACL acl = new MailboxACL()
            .apply(MailboxACL.command().rights(Right.Read, Right.Write).forUser(BOB).asAddition())
            .apply(MailboxACL.command().rights(Right.Read, Right.Write, Right.Administer).forUser(CEDRIC).asAddition());
        MailboxACL actual = storeRightManager.filteredForSession(
            new Mailbox(INBOX_ALICE, UID_VALIDITY, MAILBOX_ID), acl, MailboxSessionUtil.create(BOB));
        assertThat(actual.getEntries()).containsKey(MailboxACL.EntryKey.createUserEntryKey(BOB));
    }

    @Test
    void filteredForSessionShouldBeEmptyWhenTheUserHasNoEntry() throws UnsupportedRightException {
        MailboxACL acl = new MailboxACL()
            .apply(MailboxACL.command().rights(Right.Read, Right.Write, Right.Administer).forUser(CEDRIC).asAddition());
        MailboxACL actual = storeRightManager.filteredForSession(
            new Mailbox(INBOX_ALICE, UID_VALIDITY, MAILBOX_ID), acl, MailboxSessionUtil.create(BOB));
        assertThat(actual).isEqualTo(MailboxACL.EMPTY);
    }

    @Test
    void filteredForSessionShouldBeIdentityWhenAProviderGrantsAdminister() throws UnsupportedRightException {
        StoreRightManager testee = new StoreRightManager(mock(MailboxSessionMapperFactory.class), mailboxAclResolver, eventBus,
            ImplicitRightsProviderAggregate.withDefaults(mailboxAclResolver,
                new DomainImplicitRightsProvider("#Shared", "shared", new MailboxACL.Rfc4314Rights(Right.Lookup, Right.Administer))));
        MailboxACL acl = new MailboxACL(new MailboxACL.Entry("cedric@domain.tld", Right.Read));
        Mailbox mailbox = new Mailbox(new MailboxPath("#Shared", Username.of("shared@domain.tld"), "Templates"), UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(acl);

        assertThat(testee.filteredForSession(mailbox, acl, MailboxSessionUtil.create(Username.of("bob@domain.tld"))))
            .isEqualTo(acl);
    }

    @Test
    void areDomainsDifferentShouldReturnTrueWhenOneHasDomainNotTheOther() {
        assertThat(storeRightManager.areDomainsDifferent("user@domain.org", Username.of("otherUser"))).isTrue();
    }

    @Test
    void areDomainsDifferentShouldReturnTrueWhenOtherHasDomainNotTheOne() {
        assertThat(storeRightManager.areDomainsDifferent("user", Username.of("otherUser@domain.org"))).isTrue();
    }

    @Test
    void areDomainsDifferentShouldReturnFalseWhenNoDomain() {
        assertThat(storeRightManager.areDomainsDifferent("user", Username.of("otherUser"))).isFalse();
    }

    @Test
    void areDomainsDifferentShouldReturnTrueWhenDomainsAreDifferent() {
        assertThat(storeRightManager.areDomainsDifferent("user@domain.org", Username.of("otherUser@otherdomain.org"))).isTrue();
    }

    @Test
    void areDomainsDifferentShouldReturnFalseWhenDomainsAreIdentical() {
        assertThat(storeRightManager.areDomainsDifferent("user@domain.org", Username.of("otherUser@domain.org"))).isFalse();
    }

    @Test
    void assertUserHasAccessToShareeDomainsShouldThrowWhenOneDomainIsDifferent() throws Exception  {
        MailboxACL mailboxACL = new MailboxACL(new MailboxACL.Entry("a@domain.org", Right.Write), 
                new MailboxACL.Entry("b@otherdomain.org", Right.Write), 
                new MailboxACL.Entry("c@domain.org", Right.Write));
        
        assertThatThrownBy(() -> storeRightManager.assertUserHasAccessToShareeDomains(Username.of("user@domain.org"), mailboxACL.getEntries()))
            .isInstanceOf(DifferentDomainException.class);
    }

    @Test
    void assertUserHasAccessToShareeDomainsShouldNotThrowWhenDomainsAreIdentical() throws Exception  {
        MailboxACL mailboxACL = new MailboxACL(new MailboxACL.Entry("a@domain.org", Right.Write), 
                new MailboxACL.Entry("b@domain.org", Right.Write), 
                new MailboxACL.Entry("c@domain.org", Right.Write));
        
        storeRightManager.assertUserHasAccessToShareeDomains(Username.of("user@domain.org"), mailboxACL.getEntries());
    }

    @Test
    void assertUserHasAccessToShareDomainsShouldNotThrowOnDifferentDomainsWhenCrossDomainAccessEnabled() throws Exception  {
        try {
            StoreRightManager.IS_CROSS_DOMAIN_ACCESS_ALLOWED = true;

            MailboxACL mailboxACL = new MailboxACL(new MailboxACL.Entry("a@domain.org", Right.Write),
                    new MailboxACL.Entry("b@otherdomain.org", Right.Write),
                    new MailboxACL.Entry("c@domain.org", Right.Write));

            storeRightManager.assertUserHasAccessToShareeDomains(Username.of("user@domain.org"), mailboxACL.getEntries());
        } finally {
            StoreRightManager.IS_CROSS_DOMAIN_ACCESS_ALLOWED = false;
        }
    }

    @Test
    void applyRightsCommandShouldThrowWhenDomainsAreDifferent() throws Exception {
        MailboxPath mailboxPath = MailboxPath.forUser(Username.of("user@domain.org"), "mailbox");
        Mailbox mailbox = new Mailbox(mailboxPath, UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.Administer)));
        when(mockedMailboxMapper.findMailboxByPath(mailboxPath)).thenReturn(Mono.just(mailbox));
        ACLCommand aclCommand = MailboxACL.command()
            .forUser(Username.of("otherUser@otherdomain.org"))
            .rights(MailboxACL.FULL_RIGHTS)
            .asAddition();
       
        assertThatThrownBy(() -> storeRightManager.applyRightsCommand(mailboxPath, aclCommand, aliceSession))
            .isInstanceOf(DifferentDomainException.class);
    }

    @Test
    void applyRightsCommandShouldNotThrowOnDifferentDomainsWhenCrossDomainEnabled() throws MailboxException {
        try {
            StoreRightManager.IS_CROSS_DOMAIN_ACCESS_ALLOWED = true;

            MailboxPath mailboxPath = MailboxPath.forUser(Username.of("user@domain.org"), "mailbox");
            Mailbox mailbox = new Mailbox(mailboxPath, UID_VALIDITY, MAILBOX_ID);
            mailbox.setACL(new MailboxACL(new MailboxACL.Entry(MailboxFixture.ALICE.asString(), Right.Administer)));
            ACLCommand aclCommand = MailboxACL.command()
                    .forUser(Username.of("otherUser@otherdomain.org"))
                    .rights(Right.Read)
                    .asAddition();

            when(mockedMailboxMapper.findMailboxByPath(mailboxPath)).thenReturn(Mono.just(mailbox));
            when(mockedMailboxMapper.updateACL(mailbox, aclCommand)).thenReturn(Mono.just(ACLDiff.computeDiff(MailboxACL.EMPTY, new MailboxACL(
                    new MailboxACL.Entry("user@domain.org", Right.Read)
            ))));
            when(eventBus.dispatch(any(Event.class), any(MailboxIdRegistrationKey.class))).thenReturn(Mono.empty());

            assertThatCode(() -> storeRightManager.applyRightsCommand(mailboxPath, aclCommand, aliceSession))
                    .doesNotThrowAnyException();
        } finally {
            StoreRightManager.IS_CROSS_DOMAIN_ACCESS_ALLOWED = false;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"anyone", "authenticated"})
    void applyRightsCommandShouldAcceptPostForAnyoneAndAuthenticated(String specialName) throws Exception {
        MailboxPath mailboxPath = aliceMailboxAcceptingAclUpdates();

        assertThatCode(() -> storeRightManager.applyRightsCommand(mailboxPath, MailboxACL.command()
                .key(specialKey(specialName, false))
                .rights(Right.Post)
                .asAddition(), aliceSession))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"anyone", "authenticated"})
    void applyRightsCommandShouldThrowWhenGrantingOtherRightsThanPostToAnyoneAndAuthenticated(String specialName) throws Exception {
        MailboxPath mailboxPath = aliceMailboxAcceptingAclUpdates();

        assertThatThrownBy(() -> storeRightManager.applyRightsCommand(mailboxPath, MailboxACL.command()
                .key(specialKey(specialName, false))
                .rights(Right.Lookup, Right.Read)
                .asAddition(), aliceSession))
            .isInstanceOf(DifferentDomainException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"anyone", "authenticated"})
    void setRightsShouldThrowWhenGrantingOtherRightsThanPostToAnyoneAndAuthenticated(String specialName) throws Exception {
        MailboxPath mailboxPath = aliceMailboxAcceptingAclUpdates();

        assertThatThrownBy(() -> storeRightManager.setRights(mailboxPath,
                new MailboxACL(new MailboxACL.Entry(specialKey(specialName, false), new MailboxACL.Rfc4314Rights(Right.Post, Right.Insert))),
                aliceSession))
            .isInstanceOf(DifferentDomainException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"anyone", "authenticated"})
    void applyRightsCommandShouldAcceptAnyRightsForAnyoneAndAuthenticatedWhenCrossDomainEnabled(String specialName) throws Exception {
        try {
            StoreRightManager.IS_CROSS_DOMAIN_ACCESS_ALLOWED = true;
            MailboxPath mailboxPath = aliceMailboxAcceptingAclUpdates();

            assertThatCode(() -> storeRightManager.applyRightsCommand(mailboxPath, MailboxACL.command()
                    .key(specialKey(specialName, false))
                    .rights(Right.Lookup, Right.Read)
                    .asAddition(), aliceSession))
                .doesNotThrowAnyException();
        } finally {
            StoreRightManager.IS_CROSS_DOMAIN_ACCESS_ALLOWED = false;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"anyone", "authenticated"})
    void applyRightsCommandShouldAcceptRemovingRightsFromAnyoneAndAuthenticated(String specialName) throws Exception {
        MailboxPath mailboxPath = aliceMailboxAcceptingAclUpdates();

        assertThatCode(() -> storeRightManager.applyRightsCommand(mailboxPath, MailboxACL.command()
                .key(specialKey(specialName, false))
                .rights(Right.Lookup, Right.Read)
                .asRemoval(), aliceSession))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"anyone", "authenticated"})
    void applyRightsCommandShouldAcceptNegativeAnyoneAndAuthenticatedEntries(String specialName) throws Exception {
        MailboxPath mailboxPath = aliceMailboxAcceptingAclUpdates();

        assertThatCode(() -> storeRightManager.applyRightsCommand(mailboxPath, MailboxACL.command()
                .key(specialKey(specialName, true))
                .rights(Right.Lookup, Right.Read)
                .asAddition(), aliceSession))
            .doesNotThrowAnyException();
    }

    @Test
    void applyRightsCommandShouldAcceptAnyRightsForOwner() throws Exception {
        MailboxPath mailboxPath = aliceMailboxAcceptingAclUpdates();

        assertThatCode(() -> storeRightManager.applyRightsCommand(mailboxPath, MailboxACL.command()
                .forOwner()
                .rights(Right.Lookup, Right.Read)
                .asAddition(), aliceSession))
            .doesNotThrowAnyException();
    }

    private EntryKey specialKey(String specialName, boolean negative) {
        return new EntryKey(specialName, MailboxACL.NameType.special, negative);
    }

    private MailboxPath aliceMailboxAcceptingAclUpdates() {
        MailboxPath mailboxPath = MailboxPath.forUser(ALICE, "mailbox");
        Mailbox mailbox = new Mailbox(mailboxPath, UID_VALIDITY, MAILBOX_ID);
        when(mockedMailboxMapper.findMailboxByPath(mailboxPath)).thenReturn(Mono.just(mailbox));
        when(mockedMailboxMapper.updateACL(any(Mailbox.class), any(ACLCommand.class)))
            .thenReturn(Mono.just(ACLDiff.computeDiff(MailboxACL.EMPTY, MailboxACL.EMPTY)));
        when(mockedMailboxMapper.setACL(any(Mailbox.class), any(MailboxACL.class)))
            .thenReturn(Mono.just(ACLDiff.computeDiff(MailboxACL.EMPTY, MailboxACL.EMPTY)));
        when(eventBus.dispatch(any(Event.class), any(MailboxIdRegistrationKey.class))).thenReturn(Mono.empty());
        return mailboxPath;
    }

    @Test
    void applyRightsCommandShouldThrowWhenAdministerIsRemovedByANegativeAclEntry() throws Exception {
        // Alice holds a raw positive Administer grant, but an applicable negative ACL entry
        // (as can be set through IMAP SETACL "-alice a") removes Administer from her effective rights.
        MailboxPath mailboxPath = MailboxPath.forUser(BOB, "mailbox");
        Mailbox mailbox = new Mailbox(mailboxPath, UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL()
            .apply(MailboxACL.command().forUser(ALICE).rights(Right.Lookup, Right.Administer).asAddition())
            .apply(MailboxACL.command().key(EntryKey.createUserEntryKey(ALICE, true)).rights(Right.Administer).asAddition()));

        // Sanity check: Alice's effective rights no longer contain Administer
        assertThat(storeRightManager.hasRight(mailbox, Right.Administer, aliceSession)).isFalse();

        ACLCommand aclCommand = MailboxACL.command()
            .forUser(ALICE)
            .rights(Right.Read)
            .asAddition();

        when(mockedMailboxMapper.findMailboxByPath(mailboxPath)).thenReturn(Mono.just(mailbox));

        assertThatThrownBy(() -> storeRightManager.applyRightsCommand(mailboxPath, aclCommand, aliceSession))
            .isInstanceOf(InsufficientRightsException.class);
    }

    @Test
    void applyRightsCommandShouldNotThrowWhenEffectiveAdministerIsHeld() throws Exception {
        // Baseline counterpart: with a positive Administer grant and no negating entry,
        // the mutation is legitimately authorized.
        MailboxPath mailboxPath = MailboxPath.forUser(BOB, "mailbox");
        Mailbox mailbox = new Mailbox(mailboxPath, UID_VALIDITY, MAILBOX_ID);
        mailbox.setACL(new MailboxACL(new MailboxACL.Entry(ALICE.asString(), Right.Lookup, Right.Administer)));

        assertThat(storeRightManager.hasRight(mailbox, Right.Administer, aliceSession)).isTrue();

        ACLCommand aclCommand = MailboxACL.command()
            .forUser(ALICE)
            .rights(Right.Read)
            .asAddition();

        when(mockedMailboxMapper.findMailboxByPath(mailboxPath)).thenReturn(Mono.just(mailbox));
        when(mockedMailboxMapper.updateACL(mailbox, aclCommand)).thenReturn(Mono.just(ACLDiff.computeDiff(MailboxACL.EMPTY, MailboxACL.EMPTY)));
        when(eventBus.dispatch(any(Event.class), any(MailboxIdRegistrationKey.class))).thenReturn(Mono.empty());

        assertThatCode(() -> storeRightManager.applyRightsCommand(mailboxPath, aclCommand, aliceSession))
            .doesNotThrowAnyException();
    }

    @Test
    void filteredForSessionShouldHideOtherEntriesWhenAdministerIsRemovedByANegativeAclEntry() throws UnsupportedRightException {
        // BOB holds a raw positive Administer grant negated by an applicable negative ACL entry:
        // his effective Administer right is false, so he must not be granted full-ACL visibility.
        MailboxACL acl = new MailboxACL()
            .apply(MailboxACL.command().forUser(BOB).rights(Right.Lookup, Right.Administer).asAddition())
            .apply(MailboxACL.command().key(EntryKey.createUserEntryKey(BOB, true)).rights(Right.Administer).asAddition())
            .apply(MailboxACL.command().rights(Right.Read, Right.Write, Right.Administer).forUser(CEDRIC).asAddition());

        MailboxACL actual = storeRightManager.filteredForSession(
            new Mailbox(INBOX_ALICE, UID_VALIDITY, MAILBOX_ID), acl, MailboxSessionUtil.create(BOB));

        assertThat(actual.getEntries())
            .doesNotContainKey(EntryKey.createUserEntryKey(CEDRIC));
    }
}