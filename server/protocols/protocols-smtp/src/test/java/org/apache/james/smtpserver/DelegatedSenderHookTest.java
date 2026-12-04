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

package org.apache.james.smtpserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.apache.james.core.Domain;
import org.apache.james.core.Username;
import org.apache.james.core.builder.MimeMessageBuilder;
import org.apache.james.dnsservice.api.InMemoryDNSService;
import org.apache.james.domainlist.lib.DomainListConfiguration;
import org.apache.james.domainlist.memory.MemoryDomainList;
import org.apache.james.mailbox.DelegatedSendAs;
import org.apache.james.protocols.api.ProtocolSession;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.core.esmtp.AuthCmdHandler;
import org.apache.james.protocols.smtp.hook.HookResult;
import org.apache.james.protocols.smtp.hook.HookReturnCode;
import org.apache.james.user.memory.MemoryUsersRepository;
import org.apache.mailet.Mail;
import org.apache.mailet.base.test.FakeMail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

class DelegatedSenderHookTest {
    private static final Domain DOMAIN = Domain.of("linagora.com");
    private static final Username BOB = Username.fromLocalPartWithDomain("bob", DOMAIN);
    private static final Username ALICE = Username.fromLocalPartWithDomain("alice", DOMAIN);

    private DelegatedSendAs delegatedSendAs;
    private DelegatedSenderHook testee;

    @BeforeEach
    void setUp() throws Exception {
        delegatedSendAs = new MemoryDelegatedSendAs();
        testee = new DelegatedSenderHook(delegatedSendAs, MemoryUsersRepository.withVirtualHosting(domainList()));
    }

    private static MemoryDomainList domainList() throws Exception {
        MemoryDomainList domainList = new MemoryDomainList(new InMemoryDNSService());
        domainList.configure(DomainListConfiguration.builder()
            .autoDetect(false)
            .autoDetectIp(false)
            .defaultDomain(DOMAIN));
        return domainList;
    }

    // Alice authenticated, acting as Bob (SASL authorization identity)
    private SMTPSession session(Username username, Username authenticatedUser) {
        SMTPSession session = mock(SMTPSession.class);
        when(session.getUsername()).thenReturn(username);
        when(session.getAttachment(AuthCmdHandler.AUTHENTICATED_USER, ProtocolSession.State.Connection))
            .thenReturn(Optional.ofNullable(authenticatedUser));
        return session;
    }

    private Mail mail(Optional<String> sender) throws Exception {
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .addFrom(BOB.asString())
            .addToRecipient("cedric@other.com")
            .setSubject("subject")
            .setText("content");
        sender.ifPresent(value -> message.addHeader("Sender", value));
        return FakeMail.builder()
            .name("mail")
            .sender(BOB.asString())
            .recipient("cedric@other.com")
            .mimeMessage(message)
            .build();
    }

    private void restrictAliceToSendingOnBehalfOfBob() {
        Mono.from(delegatedSendAs.setSendAs(BOB, ALICE, false)).block();
    }

    private HookReturnCode.Action action(HookResult result) {
        return result.getResult().getAction();
    }

    @Test
    void shouldNotAddSenderWhenUnauthenticated() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        Mail mail = mail(Optional.empty());

        assertThat(action(testee.onMessage(session(null, null), mail))).isEqualTo(HookReturnCode.Action.DECLINED);
        assertThat(mail.getMessage().getHeader("Sender")).isNull();
    }

    @Test
    void shouldNotAddSenderWhenNotDelegated() throws Exception {
        Mail mail = mail(Optional.empty());

        assertThat(action(testee.onMessage(session(BOB, BOB), mail))).isEqualTo(HookReturnCode.Action.DECLINED);
        assertThat(mail.getMessage().getHeader("Sender")).isNull();
    }

    @Test
    void shouldNotAddSenderWhenTheDelegateeCanSendAsTheDelegator() throws Exception {
        Mail mail = mail(Optional.empty());

        assertThat(action(testee.onMessage(session(BOB, ALICE), mail))).isEqualTo(HookReturnCode.Action.DECLINED);
        assertThat(mail.getMessage().getHeader("Sender")).isNull();
    }

    @Test
    void shouldNotAddSenderWhenTheRestrictionIsLifted() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        Mono.from(delegatedSendAs.setSendAs(BOB, ALICE, true)).block();
        Mail mail = mail(Optional.empty());

        assertThat(action(testee.onMessage(session(BOB, ALICE), mail))).isEqualTo(HookReturnCode.Action.DECLINED);
        assertThat(mail.getMessage().getHeader("Sender")).isNull();
    }

    @Test
    void shouldAddTheDelegateeAsSenderWhenRestrictedToSendingOnBehalf() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        Mail mail = mail(Optional.empty());

        assertThat(action(testee.onMessage(session(BOB, ALICE), mail))).isEqualTo(HookReturnCode.Action.DECLINED);
        assertThat(mail.getMessage().getHeader("Sender")).containsExactly(ALICE.asString());
    }

    @Test
    void shouldAcceptTheDelegateeAsSenderWhenRestrictedToSendingOnBehalf() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        Mail mail = mail(Optional.of("Alice <" + ALICE.asString() + ">"));

        assertThat(action(testee.onMessage(session(BOB, ALICE), mail))).isEqualTo(HookReturnCode.Action.DECLINED);
        assertThat(mail.getMessage().getHeader("Sender")).containsExactly("Alice <" + ALICE.asString() + ">");
    }

    @Test
    void shouldRejectAnotherSenderWhenRestrictedToSendingOnBehalf() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();

        assertThat(action(testee.onMessage(session(BOB, ALICE), mail(Optional.of(BOB.asString())))))
            .isEqualTo(HookReturnCode.Action.DENY);
    }

    @Test
    void shouldRejectSeveralSendersWhenRestrictedToSendingOnBehalf() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();

        assertThat(action(testee.onMessage(session(BOB, ALICE), mail(Optional.of(ALICE.asString() + ", " + BOB.asString())))))
            .isEqualTo(HookReturnCode.Action.DENY);
    }

    @Test
    void restrictingADelegateeShouldNotRestrictOtherDelegatees() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        Mail mail = mail(Optional.empty());

        assertThat(action(testee.onMessage(session(BOB, Username.fromLocalPartWithDomain("cedric", DOMAIN)), mail)))
            .isEqualTo(HookReturnCode.Action.DECLINED);
        assertThat(mail.getMessage().getHeader("Sender")).isNull();
    }

    @Test
    void shouldReplaceABlankSenderWhenRestrictedToSendingOnBehalf() throws Exception {
        restrictAliceToSendingOnBehalfOfBob();
        Mail mail = mail(Optional.of(" "));

        assertThat(action(testee.onMessage(session(BOB, ALICE), mail))).isEqualTo(HookReturnCode.Action.DECLINED);
        assertThat(mail.getMessage().getHeader("Sender")).containsExactly(ALICE.asString());
    }

    @Nested
    class WithoutVirtualHosting {
        private final Username bob = Username.of("bob");
        private final Username alice = Username.of("alice");

        @BeforeEach
        void setUp() throws Exception {
            testee = new DelegatedSenderHook(delegatedSendAs, MemoryUsersRepository.withoutVirtualHosting(domainList()));
            Mono.from(delegatedSendAs.setSendAs(bob, alice, false)).block();
        }

        @Test
        void shouldAddTheDelegateeAddressAsSender() throws Exception {
            Mail mail = mail(Optional.empty());

            assertThat(action(testee.onMessage(session(bob, alice), mail))).isEqualTo(HookReturnCode.Action.DECLINED);
            assertThat(mail.getMessage().getHeader("Sender")).containsExactly(ALICE.asString());
        }

        @Test
        void shouldAcceptTheDelegateeAddressAsSender() throws Exception {
            Mail mail = mail(Optional.of(ALICE.asString()));

            assertThat(action(testee.onMessage(session(bob, alice), mail))).isEqualTo(HookReturnCode.Action.DECLINED);
            assertThat(mail.getMessage().getHeader("Sender")).containsExactly(ALICE.asString());
        }

        @Test
        void shouldRejectAnotherSender() throws Exception {
            assertThat(action(testee.onMessage(session(bob, alice), mail(Optional.of(BOB.asString())))))
                .isEqualTo(HookReturnCode.Action.DENY);
        }
    }
}
