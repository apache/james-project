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

package org.apache.james.transport.mailets;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Collection;
import java.util.EnumSet;
import java.util.List;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.james.core.Domain;
import org.apache.james.core.MailAddress;
import org.apache.james.dnsservice.api.InMemoryDNSService;
import org.apache.james.domainlist.lib.DomainListConfiguration;
import org.apache.james.domainlist.memory.MemoryDomainList;
import org.apache.james.rrt.api.RecipientRewriteTableConfiguration;
import org.apache.james.rrt.lib.Mapping;
import org.apache.james.rrt.lib.MappingSource;
import org.apache.james.rrt.lib.MappingsImpl;
import org.apache.james.rrt.memory.MemoryRecipientRewriteTable;
import org.apache.james.util.MimeMessageUtil;
import org.apache.mailet.Attribute;
import org.apache.mailet.AttributeName;
import org.apache.mailet.AttributeValue;
import org.apache.mailet.DsnParameters;
import org.apache.mailet.DsnParameters.Notify;
import org.apache.mailet.DsnParameters.RecipientDsnParameters;
import org.apache.mailet.Mail;
import org.apache.mailet.PerRecipientHeaders;
import org.apache.mailet.PerRecipientHeaders.Header;
import org.apache.mailet.ProcessingState;
import org.apache.mailet.base.MailAddressFixture;
import org.apache.mailet.base.test.FakeMail;
import org.apache.mailet.base.test.FakeMailContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

class RecipientRewriteTableProcessorTest {
    private static final String NONEDOMAIN = "nonedomain";
    private static final String INVALID_MAIL_ADDRESS = "server-dev@";

    private FakeMail mail;
    private MimeMessage message;
    private MappingsImpl mappings;
    private FakeMailContext mailetContext;
    private MailAddress nonDomainWithDefaultLocal;
    private MemoryDomainList domainList;
    private MemoryRecipientRewriteTable virtualTableStore;
    private RecipientRewriteTableProcessor processor;

    @BeforeEach
    void setup() throws Exception {
        domainList = new MemoryDomainList(new InMemoryDNSService());
        virtualTableStore = new MemoryRecipientRewriteTable();
        virtualTableStore.setConfiguration(RecipientRewriteTableConfiguration.DEFAULT_ENABLED);

        mailetContext = FakeMailContext.defaultContext();
        processor = new RecipientRewriteTableProcessor(virtualTableStore, domainList, mailetContext);
        mail = FakeMail.builder().name("mail")
            .sender(MailAddressFixture.ANY_AT_JAMES)
            .mimeMessage(MimeMessageUtil.mimeMessageFromBytes("h: v\r\n".getBytes(UTF_8)))
            .build();
        mappings = MappingsImpl.builder()
                .add(MailAddressFixture.ANY_AT_JAMES.toString())
                .build();
        message = MimeMessageUtil.mimeMessageFromBytes("h: v\r\n".getBytes(UTF_8));

        nonDomainWithDefaultLocal = new MailAddress(NONEDOMAIN + "@" + MailAddressFixture.JAMES_LOCAL);
    }

    @Test
    void handleMappingsShouldThrowExceptionWhenMappingsContainAtLeastOneNoneDomainObjectButCannotGetDefaultDomain() throws Exception {
        mappings = MappingsImpl.builder()
                .add(MailAddressFixture.ANY_AT_JAMES.toString())
                .add(NONEDOMAIN)
                .add(MailAddressFixture.OTHER_AT_JAMES.toString())
                .build();

        assertThatThrownBy(() ->
                processor.handleMappings(mappings, FakeMail.builder().name("mail").sender(MailAddressFixture.ANY_AT_JAMES).build(), MailAddressFixture.OTHER_AT_JAMES))
            .isInstanceOf(MessagingException.class);
    }

    @Test
    void handleMappingsShouldDoNotCareDefaultDomainWhenMappingsDoesNotContainAnyNoneDomainObject() throws Exception {
        mappings = MappingsImpl.builder()
                .add(MailAddressFixture.ANY_AT_JAMES.toString())
                .add(MailAddressFixture.OTHER_AT_JAMES.toString())
                .build();

        processor.handleMappings(mappings, mail, MailAddressFixture.OTHER_AT_JAMES);
    }

    @Test
    void handleMappingsShouldReturnTheMailAddressBelongToLocalServer() throws Exception {
        defineDefaultDomain(MailAddressFixture.JAMES_LOCAL);
        mappings = MappingsImpl.builder()
                .add(MailAddressFixture.ANY_AT_JAMES.toString())
                .add(NONEDOMAIN)
                .add(MailAddressFixture.OTHER_AT_JAMES.toString())
                .build();

        Collection<MailAddress> result = processor.handleMappings(mappings, mail, MailAddressFixture.OTHER_AT_JAMES);

        assertThat(result).containsOnly(nonDomainWithDefaultLocal);
    }

    @Test
    void handleMappingsShouldReturnTheOnlyMailAddressBelongToLocalServer() throws Exception {
        defineDefaultDomain(MailAddressFixture.JAMES2_APACHE_ORG);

        mappings = MappingsImpl.builder()
                .add(MailAddressFixture.ANY_AT_JAMES.toString())
                .add(NONEDOMAIN)
                .add(MailAddressFixture.ANY_AT_LOCAL.toString())
                .add(MailAddressFixture.OTHER_AT_JAMES.toString())
                .build();

        Collection<MailAddress> result = processor.handleMappings(mappings, mail, MailAddressFixture.OTHER_AT_JAMES);

        assertThat(result).containsOnly(MailAddressFixture.ANY_AT_LOCAL);
    }

    @Test
    void handleMappingsShouldRemoveMappingElementWhenCannotCreateMailAddress() throws Exception {
        defineDefaultDomain(MailAddressFixture.JAMES_LOCAL);
        mappings = MappingsImpl.builder()
                .add(MailAddressFixture.ANY_AT_JAMES.toString())
                .add(NONEDOMAIN)
                .add(INVALID_MAIL_ADDRESS)
                .add(MailAddressFixture.OTHER_AT_JAMES.toString())
                .build();

        Collection<MailAddress> result = processor.handleMappings(mappings, mail, MailAddressFixture.OTHER_AT_JAMES);

        assertThat(result).containsOnly(nonDomainWithDefaultLocal);
    }

    @Test
    void handleMappingsShouldForwardEmailToRemoteServer() throws Exception {
        defineDefaultDomain(MailAddressFixture.JAMES_LOCAL);

        mappings = MappingsImpl.builder()
                .add(MailAddressFixture.ANY_AT_JAMES.toString())
                .add(NONEDOMAIN)
                .add(INVALID_MAIL_ADDRESS)
                .add(MailAddressFixture.OTHER_AT_JAMES.toString())
                .build();

        Attribute attribute = AttributeName.of("dont-loose-my-attribute").withValue(AttributeValue.of("ok ?"));
        mail.setAttribute(attribute);

        processor.handleMappings(mappings, mail, MailAddressFixture.OTHER_AT_JAMES);

        FakeMailContext.SentMail expected = FakeMailContext.sentMailBuilder()
                .sender(MailAddressFixture.ANY_AT_JAMES)
                .recipients(ImmutableList.of(MailAddressFixture.ANY_AT_JAMES, MailAddressFixture.OTHER_AT_JAMES))
                .fromMailet()
                .attribute(attribute)
                .message(message)
                .build();

        assertThat(mailetContext.getSentMails()).containsOnly(expected);
    }

    @Test
    void handleMappingsShouldNotForwardAnyEmailToRemoteServerWhenNoMoreReomoteAddress() throws Exception {
        defineDefaultDomain(MailAddressFixture.JAMES_LOCAL);

        mappings = MappingsImpl.builder()
                .add(NONEDOMAIN)
                .add(INVALID_MAIL_ADDRESS)
                .build();

        processor.handleMappings(mappings, mail, MailAddressFixture.OTHER_AT_JAMES);

        assertThat(mailetContext.getSentMails()).isEmpty();
    }
    
    @Test
    void handleMappingWithOnlyLocalRecipient() throws Exception {
        defineDefaultDomain(MailAddressFixture.JAMES_LOCAL);

        mappings = MappingsImpl.builder()
                .add(NONEDOMAIN)
                .add(INVALID_MAIL_ADDRESS)
                .add(MailAddressFixture.ANY_AT_LOCAL.toString())
                .build();

        Collection<MailAddress> result = processor.handleMappings(mappings, mail, MailAddressFixture.OTHER_AT_JAMES);

        assertThat(result).containsOnly(nonDomainWithDefaultLocal, MailAddressFixture.ANY_AT_LOCAL);
    }
    
    @Test
    void handleMappingWithOnlyRemoteRecipient() throws Exception {
        defineDefaultDomain(MailAddressFixture.JAMES_LOCAL);

        mappings = MappingsImpl.builder()
                .add(MailAddressFixture.ANY_AT_JAMES.toString())
                .add(MailAddressFixture.OTHER_AT_JAMES.toString())
                .build();

        Collection<MailAddress> result = processor.handleMappings(mappings, mail, MailAddressFixture.OTHER_AT_JAMES);

        FakeMailContext.SentMail expected = FakeMailContext.sentMailBuilder()
                .sender(MailAddressFixture.ANY_AT_JAMES)
                .recipients(ImmutableList.of(MailAddressFixture.ANY_AT_JAMES, MailAddressFixture.OTHER_AT_JAMES))
                .fromMailet()
                .message(message)
                .build();

        assertThat(mailetContext.getSentMails()).containsOnly(expected);
        assertThat(result).isEmpty();
    }
    
    @Test
    void processShouldNotRewriteRecipientWhenVirtualTableStoreReturnNullMappings() throws Exception {
        mail = FakeMail.builder()
            .name("mail")
            .mimeMessage(message)
            .recipients(MailAddressFixture.ANY_AT_JAMES, MailAddressFixture.OTHER_AT_JAMES)
            .build();

        processor.processMail(mail);

        assertThat(mail.getRecipients()).containsOnly(MailAddressFixture.ANY_AT_JAMES, MailAddressFixture.OTHER_AT_JAMES);
    }
    
    @Test
    void processShouldSendMailToAllErrorRecipientsWhenErrorMappingException() throws Exception {
        virtualTableStore.addMapping(MappingSource.fromMailAddress(MailAddressFixture.OTHER_AT_LOCAL), Mapping.error("bam"));

        mail = FakeMail.builder()
            .name("mail")
            .sender(MailAddressFixture.ANY_AT_JAMES)
            .mimeMessage(message)
            .recipients(MailAddressFixture.OTHER_AT_LOCAL, MailAddressFixture.ANY_AT_LOCAL)
            .build();

        processor.processMail(mail);

        FakeMailContext.SentMail expected = FakeMailContext.sentMailBuilder()
                .sender(MailAddressFixture.ANY_AT_JAMES)
                .recipient(MailAddressFixture.OTHER_AT_LOCAL)
                .message(message)
                .fromMailet()
                .state(Mail.ERROR)
                .build();

        assertThat(mailetContext.getSentMails()).containsOnly(expected);
        assertThat(mail.getRecipients()).containsOnly(MailAddressFixture.ANY_AT_LOCAL);
    }

    @Test
    void processShouldOnlyRejectTheRecipientRewrittenIntoAnInvalidMailAddress() throws Exception {
        virtualTableStore.addMapping(MappingSource.fromMailAddress(MailAddressFixture.OTHER_AT_LOCAL), Mapping.regex("(.*)@(.*):e[x@broken.tld"));
        virtualTableStore.addMapping(MappingSource.fromDomain(Domain.of("broken.tld")), Mapping.regex("(.*)@(.*):any@broken.tld"));

        mail = FakeMail.builder()
            .name("mail")
            .sender(MailAddressFixture.ANY_AT_JAMES)
            .mimeMessage(message)
            .recipients(MailAddressFixture.OTHER_AT_LOCAL, MailAddressFixture.ANY_AT_LOCAL)
            .build();

        processor.processMail(mail);

        assertThat(mailetContext.getSentMails())
            .containsOnly(FakeMailContext.sentMailBuilder()
                .sender(MailAddressFixture.ANY_AT_JAMES)
                .recipient(MailAddressFixture.OTHER_AT_LOCAL)
                .message(message)
                .fromMailet()
                .state(Mail.ERROR)
                .build());
        assertThat(mail.getRecipients()).containsOnly(MailAddressFixture.ANY_AT_LOCAL);
    }

    @Test
    void processShouldNotDuplicateRewrittenMailAddresses() throws Exception {
        virtualTableStore.addMapping(
            MappingSource.fromMailAddress(MailAddressFixture.OTHER_AT_LOCAL),
            Mapping.alias(MailAddressFixture.ANY_AT_LOCAL.asString()));
        virtualTableStore.addMapping(
            MappingSource.fromMailAddress(MailAddressFixture.OTHER_AT_LOCAL),
            Mapping.group(MailAddressFixture.ANY_AT_LOCAL.asString()));

        mail = FakeMail.builder()
            .name("mail")
            .sender(MailAddressFixture.ANY_AT_JAMES)
            .mimeMessage(message)
            .recipients(MailAddressFixture.OTHER_AT_LOCAL)
            .build();

        processor.processMail(mail);

        assertThat(mail.getRecipients()).containsExactly(MailAddressFixture.ANY_AT_LOCAL);
    }
    
    @Test
    void processShouldSendMailToAllErrorRecipientsWhenRecipientRewriteTableException() throws Exception {
        virtualTableStore.addMapping(MappingSource.fromMailAddress(MailAddressFixture.OTHER_AT_LOCAL), Mapping.error("bam"));

        mail = FakeMail.builder()
            .name("mail")
            .sender(MailAddressFixture.ANY_AT_JAMES)
            .mimeMessage(message)
            .recipients(MailAddressFixture.OTHER_AT_LOCAL, MailAddressFixture.ANY_AT_LOCAL)
            .build();

        processor.processMail(mail);

        FakeMailContext.SentMail expected = FakeMailContext.sentMailBuilder()
                .sender(MailAddressFixture.ANY_AT_JAMES)
                .recipient(MailAddressFixture.OTHER_AT_LOCAL)
                .message(message)
                .state(Mail.ERROR)
                .fromMailet()
                .build();

        assertThat(mailetContext.getSentMails()).containsOnly(expected);
        assertThat(mail.getRecipients()).containsOnly(MailAddressFixture.ANY_AT_LOCAL);
    }
    
    @Test
    void processShouldNotSendMailWhenNoErrorRecipients() throws Exception {
        mail = FakeMail.builder()
            .name("mail")
            .mimeMessage(message)
            .recipients(MailAddressFixture.ANY_AT_JAMES, nonDomainWithDefaultLocal)
            .build();

        processor.processMail(mail);

        assertThat(mailetContext.getSentMails()).isEmpty();
    }
    
    @Test
    void processShouldResetMailStateToGhostWhenCanNotBuildNewRecipient() throws Exception {
        virtualTableStore.addMapping(
            MappingSource.fromDomain(MailAddressFixture.JAMES_APACHE_ORG_DOMAIN),
            Mapping.of(MailAddressFixture.ANY_AT_JAMES2.asString()));

        defineDefaultDomain(MailAddressFixture.JAMES_LOCAL);

        mail = FakeMail.builder()
            .name("mail")
            .mimeMessage(message)
            .recipients(MailAddressFixture.OTHER_AT_JAMES, MailAddressFixture.ANY_AT_JAMES)
            .build();

        processor.processMail(mail);

        assertThat(mail.getState()).isEqualTo(Mail.GHOST);
        assertThat(mail.getRecipients()).isEmpty();
    }

    @Test
    void processForwardsShouldSetForwardedAttributeOnForwardedCopy() throws Exception {
        RecipientRewriteTableProcessor processorWithRewrite = new RecipientRewriteTableProcessor(
            virtualTableStore, domainList, mailetContext, new ProcessingState(Mail.ERROR), true, false);

        virtualTableStore.addMapping(
            MappingSource.fromMailAddress(MailAddressFixture.OTHER_AT_LOCAL),
            Mapping.forward(MailAddressFixture.ANY_AT_JAMES.asString()));

        mail = FakeMail.builder()
            .name("mail")
            .sender(MailAddressFixture.ANY_AT_JAMES)
            .mimeMessage(message)
            .recipients(MailAddressFixture.OTHER_AT_LOCAL)
            .build();

        processorWithRewrite.processForwards(mail);

        assertThat(mailetContext.getSentMails())
            .hasSize(1)
            .allSatisfy(sentMail -> assertThat(sentMail.getAttributes())
                .containsEntry(
                    RecipientRewriteTableProcessor.FORWARDED_ATTRIBUTE_NAME,
                    new Attribute(RecipientRewriteTableProcessor.FORWARDED_ATTRIBUTE_NAME, AttributeValue.of(true))));
    }

    @Test
    void processShouldUpdatePerRecipientHeaders() throws Exception {
        virtualTableStore.addMapping(
            MappingSource.fromMailAddress(MailAddressFixture.ANY_AT_LOCAL),
            Mapping.alias(MailAddressFixture.RECIPIENT1.asString()));
        virtualTableStore.addMapping(
            MappingSource.fromMailAddress(MailAddressFixture.ANY_AT_LOCAL),
            Mapping.alias(MailAddressFixture.RECIPIENT2.asString()));

        mail = FakeMail.builder()
            .name("mail")
            .sender(MailAddressFixture.SENDER)
            .mimeMessage(message)
            .recipients(MailAddressFixture.ANY_AT_LOCAL, MailAddressFixture.OTHER_AT_LOCAL)
            .addHeaderForRecipient(Header.builder().name("Header1-Name").value("header1 value").build(), MailAddressFixture.ANY_AT_LOCAL)
            .addHeaderForRecipient(Header.builder().name("Header2-Name").value("header2 value").build(), MailAddressFixture.OTHER_AT_LOCAL)
            .build();

        processor.processMail(mail);

        PerRecipientHeaders expected = new PerRecipientHeaders();
        expected.addHeaderForRecipient(Header.builder().name("Header1-Name").value("header1 value").build(), MailAddressFixture.RECIPIENT1);
        expected.addHeaderForRecipient(Header.builder().name("Header1-Name").value("header1 value").build(), MailAddressFixture.RECIPIENT2);
        expected.addHeaderForRecipient(Header.builder().name("Header2-Name").value("header2 value").build(), MailAddressFixture.OTHER_AT_LOCAL);
        assertThat(mail.getPerRecipientSpecificHeaders()).isEqualTo(expected);
    }

    @Test
    void processMailShouldApplyTheDsnParametersToTheNewRecipients() throws Exception {
        defineDefaultDomain(MailAddressFixture.JAMES_LOCAL);
        virtualTableStore.addMapping(MappingSource.fromMailAddress(MailAddressFixture.RECIPIENT1), Mapping.alias(MailAddressFixture.ANY_AT_LOCAL.asString()));
        virtualTableStore.addMapping(MappingSource.fromMailAddress(MailAddressFixture.RECIPIENT1), Mapping.alias(MailAddressFixture.OTHER_AT_LOCAL.asString()));
        RecipientDsnParameters onSuccess = RecipientDsnParameters.of(EnumSet.of(Notify.SUCCESS));
        RecipientDsnParameters onFailure = RecipientDsnParameters.of(EnumSet.of(Notify.FAILURE));
        mail = FakeMail.builder()
            .name("mail")
            .mimeMessage(message)
            .recipients(MailAddressFixture.RECIPIENT1, MailAddressFixture.RECIPIENT2, MailAddressFixture.RECIPIENT3)
            .build();
        mail.setDsnParameters(DsnParameters.builder()
            .addRcptParameter(MailAddressFixture.RECIPIENT1, onSuccess)
            .addRcptParameter(MailAddressFixture.RECIPIENT2, onFailure)
            .build().get());

        processor.processMail(mail);

        assertThat(mail.dsnParameters().get().getRcptParameters())
            .containsExactlyInAnyOrderEntriesOf(ImmutableMap.of(
                MailAddressFixture.ANY_AT_LOCAL, onSuccess,
                MailAddressFixture.OTHER_AT_LOCAL, onSuccess,
                MailAddressFixture.RECIPIENT2, onFailure));
    }

    @Test
    void processForwardsShouldSetHeadersOnForwardedCopy() throws Exception {
        RecipientRewriteTableProcessor processorWithRewrite = new RecipientRewriteTableProcessor(
            virtualTableStore, domainList, mailetContext, new ProcessingState(Mail.ERROR), true, false);

        virtualTableStore.addMapping(
            MappingSource.fromMailAddress(MailAddressFixture.ANY_AT_LOCAL),
            Mapping.forward(MailAddressFixture.RECIPIENT1.asString()));

        mail = FakeMail.builder()
            .name("mail")
            .sender(MailAddressFixture.SENDER)
            .mimeMessage(message)
            .recipients(MailAddressFixture.ANY_AT_LOCAL)
            .addHeaderForRecipient(Header.builder().name("Header-Name").value("header value").build(), MailAddressFixture.ANY_AT_LOCAL)
            .build();

        processorWithRewrite.processForwards(mail);

        PerRecipientHeaders expected = new PerRecipientHeaders();
        expected.addHeaderForRecipient(Header.builder().name("Header-Name").value("header value").build(), MailAddressFixture.RECIPIENT1);
        assertThat(mailetContext.getSentMails())
            .hasSize(1)
            .allSatisfy(sentMail -> assertThat(sentMail.getPerRecipientHeaders()).isEqualTo(expected));
    }

    private void defineDefaultDomain(String jamesLocal) throws ConfigurationException {
        domainList.configure(DomainListConfiguration.builder().defaultDomain(Domain.of(jamesLocal)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"auto-replied", "Auto-Replied", "auto-replied; owner-email=x", "(a comment) auto-replied"})
    void processForwardsShouldNotForwardAutoReplies(String autoSubmitted) throws Exception {
        assertThat(forwarded(autoSubmitted)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"no", "auto-generated", "auto-notified; owner-email=x"})
    void processForwardsShouldForwardNotifications(String autoSubmitted) throws Exception {
        assertThat(forwarded(autoSubmitted)).hasSize(1);
    }

    private List<FakeMailContext.SentMail> forwarded(String autoSubmitted) throws Exception {
        RecipientRewriteTableProcessor processorWithRewrite = new RecipientRewriteTableProcessor(
            virtualTableStore, domainList, mailetContext, new ProcessingState(Mail.ERROR), true, false);
        virtualTableStore.addMapping(
            MappingSource.fromMailAddress(MailAddressFixture.OTHER_AT_LOCAL),
            Mapping.forward(MailAddressFixture.ANY_AT_JAMES.asString()));
        message.setHeader("Auto-Submitted", autoSubmitted);

        processorWithRewrite.processForwards(FakeMail.builder()
            .name("mail")
            .sender(MailAddressFixture.ANY_AT_JAMES)
            .mimeMessage(message)
            .recipients(MailAddressFixture.OTHER_AT_LOCAL)
            .build());
        return mailetContext.getSentMails();
    }
}
