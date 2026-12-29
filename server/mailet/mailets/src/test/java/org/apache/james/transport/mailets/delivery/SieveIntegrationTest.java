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

package org.apache.james.transport.mailets.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.core.MailAddress;
import org.apache.james.core.MaybeSender;
import org.apache.james.core.Username;
import org.apache.james.core.builder.MimeMessageBuilder;
import org.apache.james.core.builder.MimeMessageBuilder.Header;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailetcontainer.AutomaticallySentMailDetectorImpl;
import org.apache.james.rrt.api.AliasReverseResolver;
import org.apache.james.server.core.MimeMessageWrapper;
import org.apache.james.sieverepository.api.exception.ScriptNotFoundException;
import org.apache.james.transport.mailets.Sieve;
import org.apache.james.transport.mailets.jsieve.ActionUtils;
import org.apache.james.transport.mailets.jsieve.ResourceLocator;
import org.apache.james.transport.mailets.jsieve.delivery.SieveExecutor;
import org.apache.james.user.api.UsersRepository;
import org.apache.james.util.MimeMessageUtil;
import org.apache.james.vacation.api.AccountId;
import org.apache.james.vacation.api.NotificationRegistry;
import org.apache.james.vacation.api.RecipientId;
import org.apache.james.vacation.memory.MemoryNotificationRegistry;
import org.apache.mailet.Attribute;
import org.apache.mailet.AttributeName;
import org.apache.mailet.AttributeValue;
import org.apache.mailet.Mail;
import org.apache.mailet.base.test.FakeMail;
import org.apache.mailet.base.test.FakeMailContext;
import org.apache.mailet.base.test.FakeMailetConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class SieveIntegrationTest {

    private static final String LOCAL_PART = "receiver";
    private static final String RECEIVER_DOMAIN_COM = LOCAL_PART + "@domain.com";
    private static final Username LOCAL_USER = Username.of(LOCAL_PART);

    private static final ZonedDateTime DATE_CLOSE = ZonedDateTime.parse("2016-01-16T00:00:00Z");
    private static final ZonedDateTime DATE_DEFAULT = ZonedDateTime.parse("2016-01-14T00:00:00Z");
    private static final ZonedDateTime DATE_NEW = ZonedDateTime.parse("2016-01-18T00:00:00Z");
    private static final ZonedDateTime DATE_OLD = ZonedDateTime.parse("2011-01-18T00:00:00Z");
    private static final MailboxPath NOT_SELECTED_MAILBOX = MailboxPath.forUser(LOCAL_USER, "INBOX.not.selected");
    private static final MailboxPath SELECTED_MAILBOX = MailboxPath.forUser(LOCAL_USER, "INBOX.select");
    private static final MailboxPath INBOX = MailboxPath.inbox(LOCAL_USER);
    private static final MailboxPath INBOX_ANY = MailboxPath.forUser(LOCAL_USER, "INBOX.any");

    private static final AttributeName ATTRIBUTE_NAME = AttributeName.of("DeliveryPaths_" + LOCAL_PART);
    private static final Attribute ATTRIBUTE_INBOX = new Attribute(ATTRIBUTE_NAME, AttributeValue.of(ImmutableList.of(AttributeValue.of(expressMailboxNameWithSlash(INBOX.getName())))));
    private static final Attribute ATTRIBUTE_INBOX_ANY = new Attribute(ATTRIBUTE_NAME, AttributeValue.of(ImmutableList.of(AttributeValue.of(expressMailboxNameWithSlash(INBOX_ANY.getName())))));
    private static final Attribute ATTRIBUTE_SELECTED_MAILBOX = new Attribute(ATTRIBUTE_NAME, AttributeValue.of(ImmutableList.of(AttributeValue.of(expressMailboxNameWithSlash(SELECTED_MAILBOX.getName())))));
    private static final Attribute ATTRIBUTE_NOT_SELECTED_MAILBOX = new Attribute(ATTRIBUTE_NAME, AttributeValue.of(ImmutableList.of(AttributeValue.of(expressMailboxNameWithSlash(NOT_SELECTED_MAILBOX.getName())))));
    private static final AttributeName ATTRIBUTE_NAME_DOMAIN = AttributeName.of("DeliveryPaths_" + RECEIVER_DOMAIN_COM);
    private static final Attribute ATTRIBUTE_INBOX_DOMAIN = new Attribute(ATTRIBUTE_NAME_DOMAIN, AttributeValue.of(ImmutableList.of(AttributeValue.of(expressMailboxNameWithSlash(INBOX.getName())))));

    private static final Attribute REDIRECTED_FROM_RECEIVER = new Attribute(ActionUtils.REDIRECT_HISTORY,
        AttributeValue.of(ImmutableList.of(AttributeValue.of(RECEIVER_DOMAIN_COM))));

    private static final String OTHER_RECEIVER = "source@domain.com";
    private static final String REDIRECT_TARGET = "redirect@apache.org";

    private Sieve testee;
    private UsersRepository usersRepository;
    private ResourceLocator resourceLocator;
    private FakeMailContext fakeMailContext;
    private ZonedDateTime now;
    private MemoryNotificationRegistry notificationRegistry;

    @FunctionalInterface
    interface AttributeEquals {
        void isEqualTo(Attribute other);
    }

    public static AttributeEquals assertThatAttribute(Attribute attribute) {
        return other -> {
            assertThat(attribute.getName()).isEqualTo(other.getName());
            assertThat(unbox(attribute)).isEqualTo(unbox(other));
        };
    }

    public static AttributeEquals assertThatAttribute(Optional<Attribute> attribute) {
        return assertThatAttribute(attribute.get());
    }

    static Pair<AttributeName, String> unbox(Attribute attribute) {
        Collection<AttributeValue> collection = (Collection<AttributeValue>) attribute.getValue().getValue();
        return Pair.of(attribute.getName(), (String) collection.stream().findFirst().get().getValue());
    }

    @BeforeEach
    void setUp() throws Exception {
        resourceLocator = mock(ResourceLocator.class);
        usersRepository = mock(UsersRepository.class);
        fakeMailContext = FakeMailContext.builder().logger(mock(Logger.class)).build();

        now = DATE_DEFAULT;

        notificationRegistry = new MemoryNotificationRegistry(() -> now);
        testee = new Sieve(usersRepository, resourceLocator, notificationRegistry, new AutomaticallySentMailDetectorImpl());
        testee.init(FakeMailetConfig.builder().mailetName("Sieve").mailetContext(fakeMailContext).build());
    }

    @Test
    void serviceShouldNotModifyEmailWhenErrorRetrievingScript() throws Exception {
        when(usersRepository.supportVirtualHosting()).thenReturn(true);
        when(usersRepository.getUsername(new MailAddress(RECEIVER_DOMAIN_COM))).thenReturn(Username.of(RECEIVER_DOMAIN_COM));
        when(resourceLocator.get(new MailAddress(RECEIVER_DOMAIN_COM))).thenThrow(new ScriptNotFoundException());

        FakeMail mail = createMail();
        testee.service(mail);

        assertThat(mail.getAttribute(ATTRIBUTE_NAME_DOMAIN)).isEmpty();
        assertThat(mail.getState()).isEqualTo(Mail.DEFAULT);
    }

    @Test
    void mailShouldBeWellDeliveredByDefaultToUserWhenVirtualHostingIsTurnedOn() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/keep.script");
        when(usersRepository.supportVirtualHosting()).thenReturn(true);
        when(usersRepository.getUsername(new MailAddress(RECEIVER_DOMAIN_COM))).thenReturn(Username.of(RECEIVER_DOMAIN_COM));

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME_DOMAIN)).isEqualTo(ATTRIBUTE_INBOX_DOMAIN);
    }

    @Test
    void mailShouldBeWellDeliveredByDefaultToUserWhenvirtualHostingIsTurnedOff() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/keep.script");
        when(usersRepository.supportVirtualHosting()).thenReturn(false);
        when(usersRepository.getUsername(new MailAddress("receiver@localhost"))).thenReturn(Username.of("receiver"));

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
    }

    @Test
    void keepScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/keep.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
    }

    @Test
    void discardScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/discard.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThat(mail.getRecipients()).isEmpty();
    }

    @Test
    void fileintoScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/fileinto.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX_ANY);
    }


    // ANCHOR
    @Test
    void shouldSupportSeveralRecipientsWhenFileInto() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/fileinto.script");
        when(usersRepository.getUsername(new MailAddress("other@domain.tld"))).thenReturn(Username.of("other@domain.tld"));
        when(resourceLocator.get(new MailAddress("other@domain.tld"))).thenThrow(new ScriptNotFoundException());

        FakeMail mail = createMail();
        mail.setRecipients(ImmutableList.of(new MailAddress(RECEIVER_DOMAIN_COM), new MailAddress("other@domain.tld")));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX_ANY);
    }

    @Test
    void allOfAllFalseScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/allofAllFalse.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void allOfOneFalseScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/allofOneFalse.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void allOfAllTrueScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/allofAllTrue.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void anyOfAllFalseScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/anyofAllFalse.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void falseScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/false.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void trueScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/true.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void notFalseScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/notFalse.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void notTrueScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/notTrue.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void anyOfOneFalseScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/anyofOneFalse.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void anyOfAllTrueScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/anyofAllTrue.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void stopScriptShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/stop.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
    }

    @Test
    void headerScriptShouldWorkIfHeaderIsAbsent() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/header.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void headerInstructionShouldSupportFoldedEncodedHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/headerEncodedFolded.script");

        FakeMail mail = FakeMail.builder()
            .name("name")
            .mimeMessage(MimeMessageUtil.mimeMessageFromStream(
                ClassLoader.getSystemResourceAsStream("eml/gmail.eml")))
            .state(Mail.DEFAULT)
            .recipient(RECEIVER_DOMAIN_COM)
            .sender("sender@any.com")
            .build();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME))
            .isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }


    @ParameterizedTest
    @ValueSource(strings = {"big sale!", "big sale! ", "big sale! \t", "  big sale!", "big sale!\r\n ", "=?UTF-8?Q?big_sale!?= "})
    void headerTestShouldIgnoreSurroundingWhitespace(String subject) throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/headerSurroundingWhitespace.script");

        FakeMail mail = createMail();
        mail.setMessage(MimeMessageUtil.mimeMessageFromString("Subject: " + subject + "\r\n\r\nbody\r\n"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void headerScriptShouldWorkIfHeaderIsPresent() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/header.script");

        FakeMail mail = createMailWithSubject("JAMES-1620 revolution");
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void sizeOverScriptShouldWorkIfUnderLimit() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/sizeOver.script");

        FakeMail mail = createMail();
        mail.setMessageSize(100);
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void sizeUnderScriptShouldWorkIfUnderLimit() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/sizeUnder.script");

        FakeMail mail = createMail();
        mail.setMessageSize(100);
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void sizeOverScriptShouldWorkIfOverLimit() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/sizeOver.script");

        FakeMail mail = createMail();
        mail.setMessageSize(1000);
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void sizeUnderScriptShouldWorkIfOverLimit() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/sizeUnder.script");

        FakeMail mail = createMail();
        mail.setMessageSize(1000);
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressLocalPartShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressLocalPart.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source@any.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }


    @Test
    void addressLocalPartShouldMatchInAFoldedHeader() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressLocalPart.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "other@any.com,\r\n source@any.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressLocalPartShouldMatchWhenAnotherHeaderIsInvalid() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressLocalPart.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "invalid@@any.com"), new Header("Cc", "source@any.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressLocalPartShouldMatchWhenAnotherAddressOfTheHeaderIsInvalid() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressLocalPart.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "invalid@@any.com, source@any.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressLocalPartShouldNotMatchAnAddressWithoutDomain() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressLocalPart.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressLocalPartShouldOnlyMatchLocalPart() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressLocalPart.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source1@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }


    @Test
    void addressDomainShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressDomain.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source1@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressDomainShouldOnlyMatchLocalPart() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressDomain.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source@domain.org"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressBccAllShouldNotMatchOtherHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllBcc.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressBccAllShouldMatchSpecifiedAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllBcc.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Bcc", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressBccAllShouldNotMatchOtherAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllBcc.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Bcc", "source2@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressBccAllShouldNotMatchOtherDomain() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllBcc.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Bcc", "source@domain.org"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void redirectShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/redirect.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThat(mail.getRecipients()).isEmpty();
        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender("sender@any.com")
            .recipient(new MailAddress("redirect@apache.org"))
            .attribute(REDIRECTED_FROM_RECEIVER)
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails())
            .containsExactly(expectedSentMail);
    }

    @Test
    void redirectToSelfShouldHappenOnlyOnce() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/redirectToSelf.script");
        FakeMail mail = createMail();
        testee.service(mail);
        assertThat(fakeMailContext.getSentMails()).hasSize(1);

        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/redirectToSelf.script");
        FakeMail redirectedMail = createMail();
        fakeMailContext.getSentMails().getFirst().getAttributes().values().forEach(redirectedMail::setAttribute);
        testee.service(redirectedMail);

        assertThat(fakeMailContext.getSentMails())
            .filteredOn(sentMail -> sentMail.getAttributes().containsKey(ActionUtils.REDIRECT_HISTORY))
            .hasSize(1);
        assertThat(redirectedMail.getRecipients()).containsOnly(new MailAddress(RECEIVER_DOMAIN_COM));
    }

    @Test
    void redirectShouldBeRefusedWhenTheTargetAlreadyRedirectedTheMail() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/redirect.script");
        FakeMail mail = createMail();
        mail.setAttribute(new Attribute(ActionUtils.REDIRECT_HISTORY,
            AttributeValue.of(ImmutableList.of(AttributeValue.of("redirect@apache.org")))));

        testee.service(mail);

        assertThat(fakeMailContext.getSentMails())
            .noneMatch(sentMail -> sentMail.getRecipients().stream().map(MailAddress::asString).anyMatch(REDIRECT_TARGET::equals));
        assertThat(mail.getRecipients()).containsOnly(new MailAddress(RECEIVER_DOMAIN_COM));
    }

    @Test
    void redirectShouldBeRefusedAfterTooManyRedirections() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/redirect.script");
        FakeMail mail = createMail();
        mail.setAttribute(new Attribute(ActionUtils.REDIRECT_HISTORY,
            AttributeValue.of(IntStream.range(0, ActionUtils.MAX_REDIRECT_HOPS)
                .mapToObj(i -> AttributeValue.of("user" + i + "@other.com"))
                .collect(ImmutableList.toImmutableList()))));

        testee.service(mail);

        assertThat(fakeMailContext.getSentMails())
            .noneMatch(sentMail -> sentMail.getRecipients().stream().map(MailAddress::asString).anyMatch(REDIRECT_TARGET::equals));
        assertThat(mail.getRecipients()).containsOnly(new MailAddress(RECEIVER_DOMAIN_COM));
    }

    @Test
    void rejectShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/reject.script");

        FakeMail mail = createMail();
        testee.service(mail);

        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .recipient("sender@any.com")
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails())
            .containsExactly(expectedSentMail);
        assertThat(mail.getRecipients()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"alice", "a@b, <"})
    void rejectShouldAnswerTheEnvelopeSenderWhenFromIsNotUsable(String from) throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/reject.script");

        FakeMail mail = createMail();
        mail.getMessage().setHeader("From", from);
        testee.service(mail);

        assertThat(fakeMailContext.getSentMails())
            .extracting(FakeMailContext.SentMail::getRecipients)
            .containsExactly(ImmutableList.of(new MailAddress("sender@any.com")));
        assertThat(mail.getRecipients()).isEmpty();
    }

    @Test
    void rejectShouldOnlyAnswerTheEnvelopeSender() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/reject.script");

        FakeMail mail = createMail();
        mail.getMessage().setHeader("From", "from@other.com");
        mail.getMessage().setHeader("Reply-To", "a@x.com, b@y.com, c@z.com");
        testee.service(mail);

        assertThat(fakeMailContext.getSentMails())
            .extracting(FakeMailContext.SentMail::getRecipients)
            .containsExactly(ImmutableList.of(new MailAddress("sender@any.com")));
        assertThat(fakeMailContext.getSentMails().get(0).getMsg().getHeader("To"))
            .containsExactly("sender@any.com");
        assertThat(mail.getRecipients()).isEmpty();
    }

    @Test
    void rejectShouldNotAnswerANullSender() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/reject.script");

        FakeMail createdMail = createMail();
        FakeMail mail = FakeMail.builder()
            .name("name")
            .mimeMessage(createdMail.getMessage())
            .state(Mail.DEFAULT)
            .recipient(RECEIVER_DOMAIN_COM)
            .sender(MaybeSender.nullSender())
            .build();
        testee.service(mail);

        assertThat(fakeMailContext.getSentMails()).isEmpty();
        assertThat(mail.getRecipients()).isEmpty();
    }

    @Test
    void rejectMDNShouldBeAReplyMarkedAsAutoReplied() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/reject.script");

        FakeMail mail = createMail();
        mail.getMessage().setHeader("Message-ID", "<original@any.com>");
        testee.service(mail);

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
        MimeMessage reply = fakeMailContext.getSentMails().get(0).getMsg();
        assertThat(reply.getHeader("Auto-Submitted")).containsExactly("auto-replied");
        assertThat(reply.getSubject()).isEqualTo("Re: Subject");
        assertThat(reply.getHeader("In-Reply-To")).containsExactly("<original@any.com>");
        assertThat(reply.getHeader("From")).containsExactly(RECEIVER_DOMAIN_COM);
    }

    @Test
    void rejectShouldWorkWhenNoMessageId() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/reject.script");

        FakeMail mail = createMail();
        mail.getMessage().removeHeader("Message-ID");
        testee.service(mail);

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
        assertThat(mail.getRecipients()).isEmpty();
    }

    @Test
    void rejectShouldWorkWhenBlankMessageId() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/reject.script");

        FakeMail mail = createMail();
        mail.getMessage().setHeader("Message-ID", " ");
        testee.service(mail);

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
        assertThat(mail.getRecipients()).isEmpty();
    }

    @Test
    void rejectShouldWorkWhenFoldedMessageId() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/reject.script");

        FakeMail mail = createMail();
        mail.getMessage().setHeader("Message-ID", "\r\n <folded@example.com>");
        testee.service(mail);

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
        assertThat(mail.getRecipients()).isEmpty();
    }

    @Test
    void rejectShouldWorkWhenMultipleRecipients() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/reject.script");
        when(usersRepository.getUsername(new MailAddress("other@domain.tld"))).thenReturn(Username.of("other@domain.tld"));
        when(resourceLocator.get(new MailAddress("other@domain.tld"))).thenThrow(new ScriptNotFoundException());

        FakeMail mail = createMail();
        mail.setRecipients(ImmutableList.of(new MailAddress(RECEIVER_DOMAIN_COM), new MailAddress("other@domain.tld")));
        testee.service(mail);

        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .recipient("sender@any.com")
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails())
            .containsExactly(expectedSentMail);
        assertThat(mail.getRecipients()).containsOnly(new MailAddress("other@domain.tld"));
    }

    @Test
    void redirectShouldWorkWhenSeveralRecipients() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/redirect.script");
        when(usersRepository.getUsername(new MailAddress("other@domain.tld"))).thenReturn(Username.of("other@domain.tld"));
        when(resourceLocator.get(new MailAddress("other@domain.tld"))).thenThrow(new ScriptNotFoundException());

        FakeMail mail = createMail();
        mail.setRecipients(ImmutableList.of(new MailAddress(RECEIVER_DOMAIN_COM), new MailAddress("other@domain.tld")));
        testee.service(mail);

        assertThat(mail.getRecipients()).containsOnly(new MailAddress("other@domain.tld"));
        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender("sender@any.com")
            .recipient(new MailAddress("redirect@apache.org"))
            .attribute(REDIRECTED_FROM_RECEIVER)
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails())
            .containsExactly(expectedSentMail);
    }

    @Test
    void addressCcAllShouldNotMatchOtherHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllCc.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Resend-From", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressCcAllShouldMatchSpecifiedAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllCc.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressCcAllShouldNotMatchOtherAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllCc.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source2@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressCcAllShouldNotMatchOtherDomain() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllCc.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source@domain.org"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressFromAllShouldNotMatchOtherHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllFrom.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Cc", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressFromAllShouldMatchSpecifiedAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllFrom.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("From", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressFromAllShouldNotMatchOtherAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllFrom.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("From", "source2@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressFromAllShouldNotMatchOtherDomain() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllFrom.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("From", "source@domain.org"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressToAllShouldNotMatchOtherHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllTo.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Resent-To", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressToAllShouldMatchSpecifiedAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllTo.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("To", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressToAllShouldNotMatchOtherAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllTo.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("To", "source2@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressToAllShouldNotMatchOtherDomain() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllTo.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("To", "source@domain.org"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressSenderAllShouldNotMatchOtherHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllSender.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("To", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressSenderAllShouldMatchSpecifiedAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllSender.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Sender", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressSenderAllShouldNotMatchOtherAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllSender.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Sender", "source2@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressSenderAllShouldNotMatchOtherDomain() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllSender.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Sender", "source@domain.org"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressResent_FromAllShouldNotMatchOtherHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllResend-From.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("From", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressResent_FromAllShouldMatchSpecifiedAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllResend-From.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Resend-From", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressResent_FromAllShouldNotMatchOtherAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllResend-From.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Resend-From", "source2@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressResent_FromAllShouldNotMatchOtherDomain() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllResend-From.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Resend-From", "source@domain.org"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressResent_ToAllShouldNotMatchOtherHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllResend-To.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("To", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressResent_ToAllShouldMatchSpecifiedAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllResend-To.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Resend-To", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void addressResent_ToAllShouldNotMatchOtherAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllResend-To.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Resend-To", "source2@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void addressResent_ToAllShouldNotMatchOtherDomain() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/addressAllResend-To.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("Resend-To", "source@domain.org"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void envelopeFromShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/envelopeFrom.script");

        FakeMail mail = createMailWithSubjectAndHeaders("Default", new Header("From", "source@domain.com"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void envelopeFromShouldNotMatchOtherAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/envelopeFromOtherSender.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void envelopeToShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/envelopeTo.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void envelopeToShouldNotMatchOtherAddress() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/envelopeToOtherReceiver.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void envelopeToShouldMatchTheEvaluatedRecipientWhenSeveralRecipients() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/envelopeTo.script");

        FakeMail mail = createMailWithSeveralRecipients();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void envelopeToShouldNotMatchOtherRecipientsWhenSeveralRecipients() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/envelopeToOtherReceiver.script");

        FakeMail mail = createMailWithSeveralRecipients();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void bodyRawShouldIgnoreCase() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyRawMatchIgnoringCase.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyRawShouldMatchWhenAnyKeyIsFound() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyRawMatchAnyKey.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyRawShouldMatchTheEncodedContentOfASinglePartMail() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyRawMatchBase64.script");

        FakeMail mail = createMail(base64Message());
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyRawShouldNotMatchTheDecodedContentOfASinglePartMail() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyRawMatchDecodedText.script");

        FakeMail mail = createMail(base64Message());
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void bodyRawShouldNotMatchTheHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyRawMatchDecodedText.script");

        FakeMail mail = createMail(parse("Subject: A text to match\r\n\r\nAnother text\r\n"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void bodyRawShouldMatchTheUpdatedContentOfAModifiedMail() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyRawMatchDecodedText.script");
        MimeMessage message = new MimeMessageWrapper(parse("Subject: Subject\r\n\r\nThe former text\r\n"));
        message.setText("A text to match");
        message.saveChanges();

        FakeMail mail = createMail(message);
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    private MimeMessage base64Message() throws Exception {
        return parse("Subject: Subject\r\n" +
            "Content-Type: text/plain; charset=UTF-8\r\n" +
            "Content-Transfer-Encoding: base64\r\n" +
            "\r\n" +
            "QSB0ZXh0IHRvIG1hdGNo\r\n");
    }

    private MimeMessage parse(String message) throws Exception {
        return MimeMessageUtil.mimeMessageFromString(message);
    }

    private FakeMail createMail(MimeMessage message) throws MessagingException {
        return FakeMail.builder()
            .name("name")
            .mimeMessage(message)
            .state(Mail.DEFAULT)
            .recipient(RECEIVER_DOMAIN_COM)
            .sender("sender@any.com")
            .build();
    }

    @Test
    void bodyContentShouldIgnoreCase() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyContentMatchIgnoringCase.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyContentShouldMatchWhenAnyKeyIsFound() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyContentMatchAnyKey.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyTextShouldIgnoreCase() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyTextMatchIgnoringCase.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyTextShouldMatchWhenAnyKeyIsFound() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyTextMatchAnyKey.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyTextShouldNotMatchWhenNoKeyIsFound() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyTextNoKeyMatch.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void bodyRawShouldNotMatchNotContainedData() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyRawInvalid.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void bodyRawShouldMatchContent() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyRawMatch.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyContentShouldMatchContent() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyContentMatch.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyContentShouldNotMatchNotContainedData() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyContentInvalid.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void bodyContentShouldNotMatchWhenWrongContentType() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyContentWrongContentType.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void bodyTextShouldNotMatchNotContainedData() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyTextInvalid.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_NOT_SELECTED_MAILBOX);
    }

    @Test
    void bodyTextShouldMatchContent() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyTextMatch.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyTextShouldMatchContentOfSinglePartMessage() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyTextMatch.script");

        FakeMail mail = createSinglePartTextMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void bodyContentShouldMatchContentOfSinglePartMessage() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyContentMatch.script");

        FakeMail mail = createSinglePartTextMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @Test
    void doubleVacationShouldNotBeExecutedAndReceiverShouldHaveANotificationAboutSieveError() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/doubleVacation.script");

        FakeMail mail = createMail();
        testee.service(mail);

        // Notification of script interpretation failure
        assertThat(fakeMailContext.getSentMails()).containsExactly(FakeMailContext.sentMailBuilder()
            .recipient(RECEIVER_DOMAIN_COM)
            .sender(new MailAddress(RECEIVER_DOMAIN_COM))
            .fromMailet()
            .attribute(new Attribute(SieveExecutor.SIEVE_NOTIFICATION, AttributeValue.of(true)))
            .build());
        // No action taken
        assertThat(mail.getAttribute(ATTRIBUTE_NAME)).isEmpty();
    }

    @Test
    void vacationShouldNotReplyAndShouldKeepTheMessageWhenNullSender() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        FakeMail mail = FakeMail.builder()
            .name("name")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setSubject("Undelivered Mail")
                .addToRecipient(RECEIVER_DOMAIN_COM)
                .setText("body"))
            .state(Mail.DEFAULT)
            .recipient(RECEIVER_DOMAIN_COM)
            .sender(MaybeSender.nullSender())
            .build();

        testee.service(mail);

        assertThat(fakeMailContext.getSentMails()).isEmpty();
        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
    }

    @Test
    void vacationShouldWork() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);

        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender(new MailAddress(RECEIVER_DOMAIN_COM))
            .recipient(new MailAddress("sender@any.com"))
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails()).containsExactly(expectedSentMail);
    }

    @Test
    void vacationShouldWorkWhenSeveralRecipients() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        when(usersRepository.getUsername(new MailAddress("other@domain.tld"))).thenReturn(Username.of("other@domain.tld"));
        when(resourceLocator.get(new MailAddress("other@domain.tld"))).thenThrow(new ScriptNotFoundException());

        FakeMail mail = createMail();
        mail.setRecipients(ImmutableList.of(new MailAddress(RECEIVER_DOMAIN_COM), new MailAddress("other@domain.tld")));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);

        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender(new MailAddress(RECEIVER_DOMAIN_COM))
            .recipient(new MailAddress("sender@any.com"))
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails()).containsExactly(expectedSentMail);
    }

    @Test
    void vacationShouldNotSendNotificationToMailingLists() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        Mail mail = createMail();
        mail.getMessage().addHeader("List-Id", "0123456789");

        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"list-id", "LIST-ID", "list-Unsubscribe"})
    void vacationShouldNotSendNotificationToMailingListsWhateverTheHeaderCase(String headerName) throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        Mail mail = createMail();
        mail.getMessage().addHeader(headerName, "0123456789");

        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @Test
    void vacationShouldGenerateNotificationEvenIfOld() throws Exception {
        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationReason.script", DATE_OLD, DATE_NEW);

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);

        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender(new MailAddress(RECEIVER_DOMAIN_COM))
            .recipient(new MailAddress("sender@any.com"))
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails()).containsExactly(expectedSentMail);
    }

    @Test
    void vacationShouldNotCancelFileIntoActionIfNotExecuted() throws Exception {
        String script = "org/apache/james/transport/mailets/delivery/vacationReasonAndFileInto.script";
        MailAddress sender = new MailAddress("sender@any.com");

        // This sents an automatic vacation reply.
        vacationReceivesMailsFrom(List.of(sender), script, DATE_DEFAULT.plusDays(3));
        assertThat(fakeMailContext.getSentMails()).hasSize(1);

        // This is 4 days after DATE_DEFAULT, so no vacation reply is sent.
        prepareTestUsingScriptAndDates(script, DATE_DEFAULT, DATE_NEW);

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void vacationDaysParameterShouldKeepDatesInRange() throws Exception {
        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationDaysReason.script", DATE_CLOSE, DATE_NEW);

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender(new MailAddress(RECEIVER_DOMAIN_COM))
            .recipient(new MailAddress("sender@any.com"))
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails()).containsExactly(expectedSentMail);
    }

    @Test
    void vacationShouldNotCancelFileIntoActionIfExecuted() throws Exception {
        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationReasonAndFileInto.script", DATE_DEFAULT, DATE_NEW);

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender(new MailAddress(RECEIVER_DOMAIN_COM))
            .recipient(new MailAddress("sender@any.com"))
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails()).containsExactly(expectedSentMail);
    }

    @Test
    void vacationFromSubjectShouldWork() throws Exception {
        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationSubjectOwnFromReason.script", DATE_DEFAULT, DATE_NEW);

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender(new MailAddress(RECEIVER_DOMAIN_COM))
            .recipient(new MailAddress("sender@any.com"))
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails()).containsExactly(expectedSentMail);
        assertThat(fakeMailContext.getSentMails().get(0).getMsg().getSubject()).isEqualTo("Vacation time");
    }

    @Test
    void vacationShouldNotUseAFromThatIsNotTheUserAsEnvelopeSender() throws Exception {
        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationSubjectFromReason.script", DATE_DEFAULT, DATE_NEW);

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender(new MailAddress(RECEIVER_DOMAIN_COM))
            .recipient(new MailAddress("sender@any.com"))
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails()).containsExactly(expectedSentMail);
    }

    @Test
    void vacationUsesFromAsEnvelopeSenderIfAliasOfTheUser() throws Exception {
        useSieveWithAlias(Username.of(LOCAL_PART), "benwa@apache.org");
        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationSubjectFromReason.script", DATE_DEFAULT, DATE_NEW);

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender(new MailAddress("benwa@apache.org"))
            .recipient(new MailAddress("sender@any.com"))
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails()).containsExactly(expectedSentMail);
    }

    @Test
    void vacationDaysAddressesShouldWork() throws Exception {
        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationDaysAddressesReason.script", DATE_CLOSE, DATE_NEW);

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        FakeMailContext.SentMail expectedSentMail = FakeMailContext.sentMailBuilder()
            .sender(new MailAddress(RECEIVER_DOMAIN_COM))
            .recipient(new MailAddress("sender@any.com"))
            .fromMailet()
            .build();
        assertThat(fakeMailContext.getSentMails()).containsExactly(expectedSentMail);
    }
    
    @Test
    void vacationReplyShouldBeMarkedAsAutoReplied() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        testee.service(createMail());

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
        assertThat(fakeMailContext.getSentMails().get(0).getMsg().getHeader("Auto-Submitted"))
            .containsExactly("auto-replied");
    }

    @Test
    void vacationReplyShouldBeFromTheUser() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        testee.service(createMail());

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
        assertThat(fakeMailContext.getSentMails().get(0).getMsg().getFrom())
            .containsExactly(new InternetAddress(RECEIVER_DOMAIN_COM));
    }

    @Test
    void vacationShouldNotReplyWhenTheUserIsNotARecipientOfTheMessageHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        testee.service(createMailWithRecipientHeader("To", "undisclosed-recipients:;"));

        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Cc", "Bcc", "Resent-To", "Resent-Cc", "Resent-Bcc"})
    void vacationShouldReplyWhenTheUserIsARecipientOfTheMessageHeaders(String headerName) throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        testee.service(createMailWithRecipientHeader(headerName, "Receiver <" + RECEIVER_DOMAIN_COM + ">, other@any.com"));

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"" + RECEIVER_DOMAIN_COM + "\" <" + RECEIVER_DOMAIN_COM + ">",
        "\"'" + RECEIVER_DOMAIN_COM + "'\" <" + RECEIVER_DOMAIN_COM + ">",
        "<" + RECEIVER_DOMAIN_COM})
    void vacationShouldReplyWhenMime4jReadsTheAddressOfTheUser(String headerValue) throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        testee.service(createMailWithRecipientHeader("To", headerValue));

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void vacationShouldReplyWhenAnotherHeaderIsNotReadable() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        FakeMail mail = createMailWithRecipientHeader("To", "Bob (x <bob@any.com>");
        mail.getMessage().addHeader("To", RECEIVER_DOMAIN_COM);
        testee.service(mail);

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    // mime4j reads a single address in each of these headers, which is invalid or is not the one of the user
    @ParameterizedTest
    @ValueSource(strings = {
        RECEIVER_DOMAIN_COM + " <" + RECEIVER_DOMAIN_COM + ">",
        "'" + RECEIVER_DOMAIN_COM + "' <" + RECEIVER_DOMAIN_COM + ">",
        RECEIVER_DOMAIN_COM + "; other@any.com",
        "\"" + RECEIVER_DOMAIN_COM + ">, <x\"@any.com",
        "=?UTF-8?Q?receiver=40domain.com=3E,_=3Cx?= <x@any.com>",
        "\"" + RECEIVER_DOMAIN_COM + "\"",
        "Bob <\"" + RECEIVER_DOMAIN_COM + "\">",
        "\"@any.com:receiver\"@domain.com"})
    void vacationShouldNotReplyWhenMime4jDoesNotReadTheAddressOfTheUser(String headerValue) throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        testee.service(createMailWithRecipientHeader("To", headerValue));

        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @Test
    void vacationShouldReplyWhenTheUserIsInAGroupOfTheMessageHeaders() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        testee.service(createMailWithRecipientHeader("To", "friends: " + RECEIVER_DOMAIN_COM + ", other@any.com;"));

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void vacationShouldNotReplyToTheUser() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        FakeMail mail = createMailFrom(new MailAddress(RECEIVER_DOMAIN_COM));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @Test
    void vacationShouldNotReplyToAnAddressOfTheUser() throws Exception {
        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationDaysAddressesReason.script", DATE_CLOSE, DATE_NEW);

        FakeMail mail = createMailFrom(new MailAddress("benwa@apache.org"));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"auto-replied", "auto-generated", "AUTO-NOTIFIED"})
    void vacationShouldNotReplyToAutoSubmittedMessages(String autoSubmitted) throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        FakeMail mail = createMail();
        mail.getMessage().setHeader("Auto-Submitted", autoSubmitted);
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"no", "No", "no (sent by a person)"})
    void vacationShouldReplyWhenAutoSubmittedIsNo(String autoSubmitted) throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        FakeMail mail = createMail();
        mail.getMessage().setHeader("Auto-Submitted", autoSubmitted);
        testee.service(mail);

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MAILER-DAEMON@any.com", "owner-list@any.com", "list-request@any.com", "listserv@any.com", "majordomo@any.com", "bot-noreply@any.com"})
    void vacationShouldNotReplyToAutomatedSenders(String sender) throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        FakeMail mail = createMailFrom(new MailAddress(sender));
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @Test
    void vacationShouldReplyOnlyOnceToTheSameSenderWithinTheInterval() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        testee.service(createMail());

        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        FakeMail secondMail = createMail();
        testee.service(secondMail);

        assertThatAttribute(secondMail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_INBOX);
        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void vacationShouldReplyToEachSender() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        testee.service(createMail());

        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        FakeMail secondMail = createMailFrom(new MailAddress("other@any.com"));
        testee.service(secondMail);

        assertThat(fakeMailContext.getSentMails())
            .extracting(FakeMailContext.SentMail::getRecipients)
            .containsExactly(ImmutableList.of(new MailAddress("sender@any.com")), ImmutableList.of(new MailAddress("other@any.com")));
    }

    @Test
    void vacationShouldReplyAgainToTheSameSenderAfterTheInterval() throws Exception {
        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationReason.script", DATE_DEFAULT, DATE_DEFAULT);
        testee.service(createMail());

        prepareTestUsingScriptAndDates("org/apache/james/transport/mailets/delivery/vacationReason.script", DATE_DEFAULT, DATE_DEFAULT.plusDays(7));
        testee.service(createMail());

        assertThat(fakeMailContext.getSentMails()).hasSize(2);
    }

    @Test
    void vacationShouldReplyOnlyOnceToTheSameSenderWithinTheNextInterval() throws Exception {
        // Several senders, so that a registry keeping the expired answers cannot pass by chance
        ImmutableList.Builder<MailAddress> sendersBuilder = ImmutableList.builder();
        for (int i = 0; i < 10; i++) {
            sendersBuilder.add(new MailAddress("sender" + i + "@any.com"));
        }
        ImmutableList<MailAddress> senders = sendersBuilder.build();

        vacationReceivesMailsFrom(senders, DATE_DEFAULT);
        vacationReceivesMailsFrom(senders, DATE_DEFAULT.plusDays(7));
        vacationReceivesMailsFrom(senders, DATE_DEFAULT.plusDays(7));

        assertThat(fakeMailContext.getSentMails()).hasSize(2 * senders.size());
    }

    @Test
    void vacationShouldReplyAgainOnceItsDaysEnded() throws Exception {
        ImmutableList<MailAddress> sender = ImmutableList.of(new MailAddress("sender@any.com"));

        vacationReceivesMailsFrom(sender, "org/apache/james/transport/mailets/delivery/vacationDaysReason.script", DATE_DEFAULT);
        vacationReceivesMailsFrom(sender, "org/apache/james/transport/mailets/delivery/vacationDaysReason.script", DATE_DEFAULT.plusDays(2));
        assertThat(fakeMailContext.getSentMails()).hasSize(1);

        vacationReceivesMailsFrom(sender, "org/apache/james/transport/mailets/delivery/vacationDaysReason.script", DATE_DEFAULT.plusDays(3));
        assertThat(fakeMailContext.getSentMails()).hasSize(2);
    }

    @Test
    void vacationShouldSendEachResponseOnceToTheSameSender() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationTwoResponses.script");
        testee.service(createMailWithSubject("come over for dinner"));

        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationTwoResponses.script");
        testee.service(createMailWithSubject("Cyrus bug"));

        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationTwoResponses.script");
        testee.service(createMailWithSubject("Cyrus bug again"));

        assertThat(fakeMailContext.getSentMails()).hasSize(2);
    }

    @Test
    void vacationShouldSendAResponseWithAnotherHandleToAnAlreadyAnsweredSender() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationHolidayHandle.script");
        testee.service(createMail());

        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationSickLeaveHandle.script");
        testee.service(createMail());

        assertThat(fakeMailContext.getSentMails()).hasSize(2);
    }

    @Test
    void vacationShouldNotSendAResponseWithTheSameHandleToAnAlreadyAnsweredSender() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationHolidayHandle.script");
        testee.service(createMail());

        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationHolidayHandleOtherReason.script");
        testee.service(createMail());

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void vacationShouldReplyAgainAfterAYearWhenItsDaysAreLonger() throws Exception {
        ImmutableList<MailAddress> sender = ImmutableList.of(new MailAddress("sender@any.com"));

        vacationReceivesMailsFrom(sender, "org/apache/james/transport/mailets/delivery/vacationLongDaysReason.script", DATE_DEFAULT);
        vacationReceivesMailsFrom(sender, "org/apache/james/transport/mailets/delivery/vacationLongDaysReason.script", DATE_DEFAULT.plusDays(366));

        assertThat(fakeMailContext.getSentMails()).hasSize(2);
    }

    @Test
    void vacationRepliesShouldNotBeSeenByTheJmapVacation() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        testee.service(createMail());

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
        assertThat(notificationRegistry.isRegistered(AccountId.fromString(RECEIVER_DOMAIN_COM),
                RecipientId.fromMailAddress(new MailAddress("sender@any.com"))).block())
            .isFalse();
    }

    @Test
    void vacationShouldNotReplyAgainWhenTheJmapVacationIsFlushed() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        testee.service(createMail());

        notificationRegistry.flush(AccountId.fromString(RECEIVER_DOMAIN_COM)).block();
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        testee.service(createMail());

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void vacationShouldNotReplyNorCancelLaterActionsWhenTheRegistryFails() throws Exception {
        testee = sieveWithRegistry(failingRegistry(Mono.error(new RuntimeException("registry is down"))));
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReasonAndFileInto.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @Test
    void vacationShouldReplyAndNotCancelLaterActionsWhenRegisteringFails() throws Exception {
        testee = sieveWithRegistry(failingRegistry(Mono.just(false)));
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReasonAndFileInto.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void vacationShouldNotReplyNorCancelLaterActionsWhenTheRegistryThrows() throws Exception {
        testee = sieveWithRegistry(throwingRegistry(true));
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReasonAndFileInto.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    @Test
    void vacationShouldReplyAndNotCancelLaterActionsWhenRegisteringThrows() throws Exception {
        testee = sieveWithRegistry(throwingRegistry(false));
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReasonAndFileInto.script");

        FakeMail mail = createMail();
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    private Sieve sieveWithRegistry(NotificationRegistry registry) throws MessagingException {
        Sieve sieve = new Sieve(usersRepository, resourceLocator, registry, new AutomaticallySentMailDetectorImpl());
        sieve.init(FakeMailetConfig.builder().mailetName("Sieve").mailetContext(fakeMailContext).build());
        return sieve;
    }

    // Throws before returning a Mono, as a registry rejecting the account id does
    private NotificationRegistry throwingRegistry(boolean throwOnLookup) {
        return new NotificationRegistry() {
            @Override
            public Mono<Void> register(AccountId accountId, RecipientId recipientId, Optional<ZonedDateTime> expiryDate) {
                throw new IllegalArgumentException("invalid account id");
            }

            @Override
            public Mono<Boolean> isRegistered(AccountId accountId, RecipientId recipientId) {
                if (throwOnLookup) {
                    throw new IllegalArgumentException("invalid account id");
                }
                return Mono.just(false);
            }

            @Override
            public Mono<Void> flush(AccountId accountId) {
                return Mono.empty();
            }
        };
    }

    private NotificationRegistry failingRegistry(Mono<Boolean> isRegistered) {
        return new NotificationRegistry() {
            @Override
            public Mono<Void> register(AccountId accountId, RecipientId recipientId, Optional<ZonedDateTime> expiryDate) {
                return Mono.error(new RuntimeException("registry is down"));
            }

            @Override
            public Mono<Boolean> isRegistered(AccountId accountId, RecipientId recipientId) {
                return isRegistered;
            }

            @Override
            public Mono<Void> flush(AccountId accountId) {
                return Mono.empty();
            }
        };
    }

    @Test
    void twoUsersInVacationShouldNotAnswerEachOtherForever() throws Exception {
        MailAddress other = new MailAddress("other@domain.com");
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");
        when(usersRepository.getUsername(other)).thenReturn(Username.of("other"));
        when(resourceLocator.get(other)).thenAnswer(any -> new ResourceLocator.UserSieveInformation(DATE_DEFAULT, DATE_DEFAULT,
            ClassLoader.getSystemResourceAsStream("org/apache/james/transport/mailets/delivery/vacationReason.script")));

        FakeMail mail = createMailFrom(other);
        testee.service(mail);
        assertThat(fakeMailContext.getSentMails()).hasSize(1);

        FakeMailContext.SentMail reply = fakeMailContext.getSentMails().get(0);
        testee.service(FakeMail.builder()
            .name("reply")
            .mimeMessage(reply.getMsg())
            .state(Mail.DEFAULT)
            .recipients(ImmutableList.copyOf(reply.getRecipients()))
            .sender(reply.getSender())
            .build());

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void sieveErrorNotificationEmailsShouldNotBeProcessed() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/keep.script");

        FakeMail mail = createMail();
        mail.setAttribute(new Attribute(SieveExecutor.SIEVE_NOTIFICATION, AttributeValue.of(true)));
        testee.service(mail);
        // check that the Sieve mailet performs normally, and nothing gets into ATTRIBUTE_NAME
        assertThat(mail.getAttribute(ATTRIBUTE_NAME)).isEmpty();
    }

    private void vacationReceivesMailsFrom(List<MailAddress> senders, ZonedDateTime scriptExecutionDate) throws Exception {
        vacationReceivesMailsFrom(senders, "org/apache/james/transport/mailets/delivery/vacationReason.script", scriptExecutionDate);
    }

    private void vacationReceivesMailsFrom(List<MailAddress> senders, String script, ZonedDateTime scriptExecutionDate) throws Exception {
        for (MailAddress sender : senders) {
            prepareTestUsingScriptAndDates(script, DATE_DEFAULT, scriptExecutionDate);
            testee.service(createMailFrom(sender));
        }
    }

    private void prepareTestUsingScript(final String script) throws Exception {
        prepareTestUsingScriptAndDates(script, DATE_DEFAULT, DATE_DEFAULT);
    }

    private void prepareTestUsingScriptAndDates(String script, ZonedDateTime scriptCreationDate, ZonedDateTime scriptExecutionDate) throws Exception {
        now = scriptExecutionDate;
        when(usersRepository.supportVirtualHosting()).thenReturn(false);
        when(usersRepository.getUsername(new MailAddress(LOCAL_PART + "@localhost"))).thenReturn(Username.of(LOCAL_PART));
        when(usersRepository.getUsername(new MailAddress(LOCAL_PART + "@domain.com"))).thenReturn(Username.of(LOCAL_PART));
        when(resourceLocator.get(new MailAddress(RECEIVER_DOMAIN_COM))).thenReturn(new ResourceLocator.UserSieveInformation(scriptCreationDate,
            scriptExecutionDate,
            ClassLoader.getSystemResourceAsStream(script)));
    }

    private FakeMail createMail() throws MessagingException, IOException {
        return createMailWithSubject("Subject");
    }

    private FakeMail createMailWithSubject(String subject) throws MessagingException {
        return createMailWithSubjectAndHeaders(subject);
    }

    private FakeMail createMailFrom(MailAddress sender) throws MessagingException {
        FakeMail mail = createMailWithSubject("Subject");
        return FakeMail.builder()
            .name("name")
            .mimeMessage(mail.getMessage())
            .state(Mail.DEFAULT)
            .recipient(RECEIVER_DOMAIN_COM)
            .sender(sender)
            .build();
    }

    @Test
    void vacationShouldReplyWhenTheMessageHeadersNameAnAliasOfTheUser() throws Exception {
        useSieveWithAlias(Username.of(LOCAL_PART), "sales@domain.com");
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        testee.service(createMailWithRecipientHeader("To", "Sales <sales@domain.com>"));

        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void vacationShouldNotReplyToAnAliasOfTheUser() throws Exception {
        useSieveWithAlias(Username.of(LOCAL_PART), "sales@domain.com");
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/vacationReason.script");

        testee.service(FakeMail.builder()
            .name("name")
            .mimeMessage(
                MimeMessageBuilder.mimeMessageBuilder()
                    .setSubject("Subject")
                    .setSender("sales@domain.com")
                    .addHeader("To", RECEIVER_DOMAIN_COM)
                    .setText("A text"))
            .state(Mail.DEFAULT)
            .recipient(RECEIVER_DOMAIN_COM)
            .sender("sales@domain.com")
            .build());

        assertThat(fakeMailContext.getSentMails()).isEmpty();
    }

    private void useSieveWithAlias(Username user, String alias) throws Exception {
        MailAddress aliasAddress = new MailAddress(alias);
        AliasReverseResolver aliasReverseResolver = username -> username.equals(user)
            ? Flux.just(aliasAddress)
            : Flux.empty();
        testee = new Sieve(usersRepository, resourceLocator, notificationRegistry, new AutomaticallySentMailDetectorImpl(), aliasReverseResolver);
        testee.init(FakeMailetConfig.builder().mailetName("Sieve").mailetContext(fakeMailContext).build());
    }

    private FakeMail createMailWithRecipientHeader(String headerName, String headerValue) throws MessagingException {
        return FakeMail.builder()
            .name("name")
            .mimeMessage(
                MimeMessageBuilder.mimeMessageBuilder()
                    .setSubject("Subject")
                    .setSender("sender@any.com")
                    .addHeader(headerName, headerValue)
                    .setText("A text"))
            .state(Mail.DEFAULT)
            .recipient(RECEIVER_DOMAIN_COM)
            .sender("sender@any.com")
            .build();
    }

    private FakeMail createMailWithSubjectAndHeaders(String subject, MimeMessageBuilder.Header... headers) throws MessagingException {
        return FakeMail.builder()
            .name("name")
            .mimeMessage(
                MimeMessageBuilder.mimeMessageBuilder()
                    .setSubject(subject)
                    .addHeaders(headers)
                    .setSender("sender@any.com")
                    .addToRecipient(RECEIVER_DOMAIN_COM)
                    .setMultipartWithBodyParts(
                        MimeMessageBuilder.bodyPartBuilder()
                            .data("A text to match, followed by some trailing content.")
                            .addHeader("Content-Type", "text/plain; charset=UTF-8")
                            .filename("file.txt")
                            .disposition(MimeBodyPart.ATTACHMENT)))
            .state(Mail.DEFAULT)
            .recipient(RECEIVER_DOMAIN_COM)
            .sender("sender@any.com")
            .build();
    }

    @Test
    void scriptShouldFailWhenComparisonBudgetIsExhausted() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyTextMatch.script");
        initWithComparisonBudget("1000");

        FakeMail mail = createMail();
        mail.setMessageSize(1000);
        testee.service(mail);

        assertThat(mail.getAttribute(ATTRIBUTE_NAME)).isEmpty();
        assertThat(fakeMailContext.getSentMails()).hasSize(1);
    }

    @Test
    void scriptShouldSucceedWithinTheConfiguredComparisonBudget() throws Exception {
        prepareTestUsingScript("org/apache/james/transport/mailets/delivery/bodyTextMatch.script");
        initWithComparisonBudget("10000");

        FakeMail mail = createMail();
        mail.setMessageSize(1000);
        testee.service(mail);

        assertThatAttribute(mail.getAttribute(ATTRIBUTE_NAME)).isEqualTo(ATTRIBUTE_SELECTED_MAILBOX);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "invalid"})
    void initShouldRejectInvalidComparisonBudget(String comparisonBudget) {
        assertThatThrownBy(() -> initWithComparisonBudget(comparisonBudget))
            .isInstanceOf(MessagingException.class);
    }

    private void initWithComparisonBudget(String comparisonBudget) throws MessagingException {
        testee.init(FakeMailetConfig.builder()
            .mailetName("Sieve")
            .mailetContext(fakeMailContext)
            .setProperty("comparisonBudget", comparisonBudget)
            .build());
    }

    private FakeMail createMailWithSeveralRecipients() throws Exception {
        MailAddress otherRecipient = new MailAddress(OTHER_RECEIVER);
        when(usersRepository.getUsername(otherRecipient)).thenReturn(Username.of("other"));
        when(resourceLocator.get(otherRecipient)).thenThrow(new ScriptNotFoundException());
        FakeMail mail = createMail();
        mail.setRecipients(ImmutableList.of(otherRecipient, new MailAddress(RECEIVER_DOMAIN_COM)));
        return mail;
    }

    private FakeMail createSinglePartTextMail() throws MessagingException {
        return FakeMail.builder()
            .name("name")
            .mimeMessage(
                MimeMessageBuilder.mimeMessageBuilder()
                    .setSubject("Subject")
                    .setSender("sender@any.com")
                    .addToRecipient(RECEIVER_DOMAIN_COM)
                    .setText("A text to match, followed by some trailing content.", "text/plain; charset=UTF-8"))
            .state(Mail.DEFAULT)
            .recipient(RECEIVER_DOMAIN_COM)
            .sender("sender@any.com")
            .build();
    }

    private static String expressMailboxNameWithSlash(String name) {
        return '/' + name.replace('.', '/');
    }
}
