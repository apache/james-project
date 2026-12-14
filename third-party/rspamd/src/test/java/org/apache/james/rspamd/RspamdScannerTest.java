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

package org.apache.james.rspamd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Collection;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;

import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.core.builder.MimeMessageBuilder;
import org.apache.james.rspamd.client.RspamdClientConfiguration;
import org.apache.james.rspamd.client.RspamdHttpClient;
import org.apache.james.rspamd.model.AnalysisResult;
import org.apache.james.util.MimeMessageUtil;
import org.apache.mailet.Attribute;
import org.apache.mailet.AttributeValue;
import org.apache.mailet.Mail;
import org.apache.mailet.PerRecipientHeaders;
import org.apache.mailet.ProcessingState;
import org.apache.mailet.base.test.FakeMail;
import org.apache.mailet.base.test.FakeMailContext;
import org.apache.mailet.base.test.FakeMailetConfig;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Mono;

class RspamdScannerTest {
    static final String INIT_SUBJECT = "initial subject";
    static final String REWRITE_SUBJECT = "rewrite subject";

    private RspamdScanner mailet;
    private RspamdHttpClient rspamdHttpClient;
    private RspamdClientConfiguration configuration;

    @BeforeEach
    void setup() throws MessagingException {
        rspamdHttpClient = mock(RspamdHttpClient.class);
        configuration = mock(RspamdClientConfiguration.class);
        when(rspamdHttpClient.checkV2(any(Mail.class)))
            .thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.NO_ACTION)
                .score(12.1F)
                .requiredScore(14F)
                .build()));
        when(configuration.usePerUserBayes())
            .thenReturn(false);

        mailet = new RspamdScanner(rspamdHttpClient, configuration);
    }

    @Test
    void requiredProcessingStateShouldReturnEmptyByDefault() throws Exception {
        mailet.init(FakeMailetConfig.builder()
            .setProperty("rewriteSubject", "true")
            .build());

        assertThat(mailet.requiredProcessingState()).isEmpty();
    }

    @Test
    void requiredProcessingStateShouldReturnVirusProcessor() throws Exception {
        mailet.init(FakeMailetConfig.builder()
            .setProperty("virusProcessor", "virus")
            .build());

        assertThat(mailet.requiredProcessingState()).containsOnly(new ProcessingState("virus"));
    }

    @Test
    void requiredProcessingStateShouldReturnRejectedProcessor() throws Exception {
        mailet.init(FakeMailetConfig.builder()
            .setProperty("rejectSpamProcessor", "rejected")
            .build());

        assertThat(mailet.requiredProcessingState()).containsOnly(new ProcessingState("rejected"));
    }

    @Test
    void requiredProcessingStateShouldReturnVirusAndRejectedProcessor() throws Exception {
        mailet.init(FakeMailetConfig.builder()
            .setProperty("virusProcessor", "virus")
            .setProperty("rejectSpamProcessor", "rejected")
            .build());

        assertThat(mailet.requiredProcessingState())
            .containsOnly(new ProcessingState("virus"),
                new ProcessingState("rejected"));
    }

    @Test
    void serviceShouldWriteSpamAttributeOnMail() throws Exception {
        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject("testing")
                .setText("Please!")
                .build())
            .build();

        mailet.service(mail);

        assertThat(
            mail.getPerRecipientSpecificHeaders()
                .getHeadersByRecipient()
                .get(new MailAddress("user1@exemple.com"))
                .stream()
                .map(PerRecipientHeaders.Header::getName)
                .collect(ImmutableList.toImmutableList()))
            .contains(RspamdScanner.FLAG_MAIL.asString(), RspamdScanner.STATUS_MAIL.asString());
    }

    @Test
    void serviceShouldAddTheSpamdResultHeaderByDefault() throws Exception {
        when(rspamdHttpClient.checkV2(any(Mail.class)))
            .thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.NO_ACTION)
                .score(1.5F)
                .requiredScore(14F)
                .spamdResult("default: False [1.50 / 14.00]; R_SPF_NA(0.50)[]")
                .build()));
        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject("testing")
                .setText("Please!")
                .build())
            .build();

        mailet.init(FakeMailetConfig.builder().build());
        mailet.service(mail);

        assertThat(mail.getPerRecipientSpecificHeaders()
            .getHeadersForRecipient(new MailAddress("user1@exemple.com")))
            .contains(PerRecipientHeaders.Header.builder()
                .name("X-Spamd-Result")
                .value("default: False [1.50 / 14.00]; R_SPF_NA(0.50)[]")
                .build());
    }

    @Test
    void serviceShouldRemoveASpamdResultHeaderWrittenBySender() throws Exception {
        when(rspamdHttpClient.checkV2(any(Mail.class)))
            .thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.REJECT)
                .score(20F)
                .requiredScore(14F)
                .spamdResult("default: True [20.00 / 14.00]")
                .build()));
        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addHeader("X-Spamd-Result", "default: False [0.00 / 14.00]")
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject("testing")
                .setText("Please!")
                .build())
            .build();

        mailet.init(FakeMailetConfig.builder().build());
        mailet.service(mail);

        assertThat(mail.getMessage().getHeader("X-Spamd-Result")).isNull();
        assertThat(mail.getPerRecipientSpecificHeaders()
            .getHeadersForRecipient(new MailAddress("user1@exemple.com"))
            .stream()
            .filter(header -> header.getName().equals("X-Spamd-Result"))
            .map(PerRecipientHeaders.Header::getValue))
            .containsOnly("default: True [20.00 / 14.00]");
    }

    @Test
    void serviceShouldFoldALongSpamdResultHeader() throws Exception {
        String longResult = "default: False [1.50 / 14.00]" + "; R_SPF_NA(0.50)[]".repeat(100);
        when(rspamdHttpClient.checkV2(any(Mail.class)))
            .thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.NO_ACTION)
                .score(1.5F)
                .requiredScore(14F)
                .spamdResult(longResult)
                .build()));
        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject("testing")
                .setText("Please!")
                .build())
            .build();

        mailet.init(FakeMailetConfig.builder().build());
        mailet.service(mail);

        String value = mail.getPerRecipientSpecificHeaders()
            .getHeadersForRecipient(new MailAddress("user1@exemple.com"))
            .stream()
            .filter(header -> header.getName().equals("X-Spamd-Result"))
            .map(PerRecipientHeaders.Header::getValue)
            .findFirst()
            .orElseThrow();
        assertThat(value.split("\r\n")).allSatisfy(line -> assertThat(line.length()).isLessThanOrEqualTo(78));
        assertThat(MimeUtility.unfold(value)).isEqualTo(longResult);
    }

    @Test
    void serviceShouldNotAddTheSpamdResultHeaderWhenDisabled() throws Exception {
        when(rspamdHttpClient.checkV2(any(Mail.class)))
            .thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.NO_ACTION)
                .score(1.5F)
                .requiredScore(14F)
                .spamdResult("default: False [1.50 / 14.00]; R_SPF_NA(0.50)[]")
                .build()));
        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject("testing")
                .setText("Please!")
                .build())
            .build();

        mailet.init(FakeMailetConfig.builder()
            .setProperty("addSpamdResultHeader", "false")
            .build());
        mailet.service(mail);

        assertThat(mail.getPerRecipientSpecificHeaders()
            .getHeadersForRecipient(new MailAddress("user1@exemple.com"))
            .stream()
            .map(PerRecipientHeaders.Header::getName))
            .doesNotContain("X-Spamd-Result");
    }

    @Test
    void serviceShouldWriteMessageAsNotSpamWhenNotSpam() throws Exception {
        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject("testing")
                .setText("Please!")
                .build())
            .build();

        mailet.service(mail);

        Collection<PerRecipientHeaders.Header> headersForRecipient = mail.getPerRecipientSpecificHeaders()
            .getHeadersForRecipient(new MailAddress("user1@exemple.com"));

        SoftAssertions.assertSoftly(softly -> {
            softly.assertThat(headersForRecipient.stream()
                    .filter(header -> header.getName().equals(RspamdScanner.FLAG_MAIL.asString()))
                    .filter(header -> header.getValue().startsWith("NO"))
                    .findAny())
                .isPresent();

            softly.assertThat(headersForRecipient.stream()
                    .filter(header -> header.getName().equals(RspamdScanner.STATUS_MAIL.asString()))
                    .filter(header -> header.getValue().startsWith("No, actions=no action"))
                    .findAny())
                .isPresent();

        });
    }

    @Test
    void serviceShouldWriteMessageAsSpamWhenSpam() throws Exception {
        MimeMessage mimeMessage = MimeMessageUtil.mimeMessageFromStream(
            ClassLoader.getSystemResourceAsStream("mail/spam/spam8.eml"));

        Mail mail = FakeMail.builder()
            .name("name")
            .remoteAddr("1.55.251.37")
            .recipient("user1@exemple.com")
            .mimeMessage(mimeMessage)
            .build();

        when(rspamdHttpClient.checkV2(any(Mail.class)))
            .thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.REJECT)
                .score(15F)
                .requiredScore(14F)
                .build()));

        mailet.init(FakeMailetConfig.builder()
            .setProperty("rewriteSubject", "true")
            .build());
        mailet.service(mail);


        Collection<PerRecipientHeaders.Header> headersForRecipient = mail.getPerRecipientSpecificHeaders()
            .getHeadersForRecipient(new MailAddress("user1@exemple.com"));

        SoftAssertions.assertSoftly(softly -> {
            softly.assertThat(headersForRecipient.stream()
                    .filter(header -> header.getName().equals(RspamdScanner.FLAG_MAIL.asString()))
                    .filter(header -> header.getValue().startsWith("YES"))
                    .findAny())
                .isPresent();

            softly.assertThat(headersForRecipient.stream()
                    .filter(header -> header.getName().equals(RspamdScanner.STATUS_MAIL.asString()))
                    .filter(header -> header.getValue().startsWith("Yes, actions=reject"))
                    .findAny())
                .isPresent();

        });
    }

    @Test
    void serviceShouldNotFailWhenAllInfos() throws Exception {
        MimeMessage mimeMessage = MimeMessageUtil.mimeMessageFromStream(
            ClassLoader.getSystemResourceAsStream("mail/ham/ham1.eml"));

        Mail mail = FakeMail.builder()
            .name("name")
            .remoteAddr("127.0.0.1")
            .sender("user1@exemple.com")
            .recipient("user1@exemple.com")
            .attribute(new Attribute(Mail.SMTP_HELO, AttributeValue.of("exemple.com")))
            .attribute(new Attribute(Mail.SMTP_AUTH_USER, AttributeValue.of("user1@exemple.com")))
            .mimeMessage(mimeMessage)
            .build();

        mailet.service(mail);

        Collection<PerRecipientHeaders.Header> headersForRecipient = mail.getPerRecipientSpecificHeaders()
            .getHeadersForRecipient(new MailAddress("user1@exemple.com"));

        assertThat(headersForRecipient.stream()
                    .filter(header -> header.getName().equals(RspamdScanner.FLAG_MAIL.asString()))
                    .filter(header -> header.getValue().startsWith("NO"))
                    .findAny())
                .isPresent();
    }

    @Test
    void shouldRewriteSubjectWhenRewriteSubjectIsTrueAndAnalysisResultHasDesiredRewriteSubject() throws Exception {
        RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
        when(rspamdHttpClient.checkV2(any(Mail.class))).thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.REWRITE_SUBJECT)
                .score(12.1F)
                .requiredScore(14F)
                .desiredRewriteSubject(REWRITE_SUBJECT)
            .build()));

        FakeMailetConfig mailetConfig = FakeMailetConfig.builder()
            .setProperty("rewriteSubject", "true")
            .build();

        mailet = new RspamdScanner(rspamdHttpClient, configuration);

        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject(INIT_SUBJECT)
                .setText("Please!")
                .build())
            .build();

        mailet.init(mailetConfig);
        mailet.service(mail);

        assertThat(mail.getMessage().getSubject()).isEqualTo(REWRITE_SUBJECT);
    }

    @Test
    void serviceShouldMoveRejetedEmailToTheSpamProcessor() throws Exception {
        RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
        when(rspamdHttpClient.checkV2(any(Mail.class))).thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.REJECT)
                .score(12.1F)
                .requiredScore(14F)
            .build()));

        FakeMailetConfig mailetConfig = FakeMailetConfig.builder()
            .setProperty("rejectSpamProcessor", "spam")
            .build();

        mailet = new RspamdScanner(rspamdHttpClient, configuration);

        Mail mail = FakeMail.builder()
            .name("name")
            .state("initial")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject(INIT_SUBJECT)
                .setText("Please!")
                .build())
            .build();

        mailet.init(mailetConfig);
        mailet.service(mail);

        assertThat(mail.getState()).isEqualTo("spam");
    }

    @Test
    void shouldSupportCustomRSpamDURL() throws Exception {
        RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
        when(rspamdHttpClient.checkV2(any(Mail.class))).thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.REJECT)
                .score(12.1F)
                .requiredScore(14F)
            .build()));

        FakeMailetConfig mailetConfig = FakeMailetConfig.builder()
            .setProperty("rejectSpamProcessor", "spam")
            .setProperty("rspamdUrl", "http://imap.failing.com")
            .setProperty("rspamdPassword", "secret")
            .setProperty("rspamdTimeout", "20000")
            .build();

        mailet = new RspamdScanner(rspamdHttpClient, configuration);

        Mail mail = FakeMail.builder()
            .name("name")
            .state("initial")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject(INIT_SUBJECT)
                .setText("Please!")
                .build())
            .build();

        mailet.init(mailetConfig);
        try {
            mailet.service(mail);
        } catch (Exception e) {
            // ignore
        }

        // We overloaded the mock supplied in the constructor
        verifyNoInteractions(rspamdHttpClient);
    }

    @Test
    void serviceShouldNotMoveRejetedEmailWhenNoSpamProcessor() throws Exception {
        RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
        when(rspamdHttpClient.checkV2(any(Mail.class))).thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.REJECT)
                .score(12.1F)
                .requiredScore(14F)
            .build()));

        FakeMailetConfig mailetConfig = FakeMailetConfig.builder()
            .build();

        mailet = new RspamdScanner(rspamdHttpClient, configuration);

        Mail mail = FakeMail.builder()
            .name("name")
            .state("initial")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject(INIT_SUBJECT)
                .setText("Please!")
                .build())
            .build();

        mailet.init(mailetConfig);
        mailet.service(mail);

        assertThat(mail.getState()).isEqualTo("initial");
    }

    @Test
    void serviceShouldNotMoveLegitimateEmailToSpamProcessor() throws Exception {
        RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
        when(rspamdHttpClient.checkV2(any(Mail.class))).thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.ADD_HEADER)
                .score(12.1F)
                .requiredScore(14F)
            .build()));

        FakeMailetConfig mailetConfig = FakeMailetConfig.builder()
            .setProperty("rejectSpamProcessor", "spam")
            .build();
        
        mailet = new RspamdScanner(rspamdHttpClient, configuration);

        Mail mail = FakeMail.builder()
            .name("name")
            .state("initial")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject(INIT_SUBJECT)
                .setText("Please!")
                .build())
            .build();

        mailet.init(mailetConfig);
        mailet.service(mail);

        assertThat(mail.getState()).isEqualTo("initial");
    }

    @Test
    void shouldNotRewriteSubjectWhenRewriteSubjectIsFalseByDefaultAndAnalysisResultHasDesiredRewriteSubject() throws Exception {
        RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
        when(rspamdHttpClient.checkV2(any(Mail.class))).thenReturn(Mono.just(AnalysisResult.builder()
            .action(AnalysisResult.Action.REWRITE_SUBJECT)
            .score(12.1F)
            .requiredScore(14F)
            .desiredRewriteSubject(REWRITE_SUBJECT)
            .build()));

        mailet = new RspamdScanner(rspamdHttpClient, configuration);

        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject(INIT_SUBJECT)
                .setText("Please!")
                .build())
            .build();

        mailet.service(mail);

        assertThat(mail.getMessage().getSubject()).isEqualTo(INIT_SUBJECT);
    }

    @Test
    void shouldNotRewriteSubjectWhenRewriteSubjectIsTrueAndAnalysisResultDoesNotHaveDesiredRewriteSubject() throws Exception {
        RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
        when(rspamdHttpClient.checkV2(any(Mail.class))).thenReturn(Mono.just(AnalysisResult.builder()
            .action(AnalysisResult.Action.NO_ACTION)
            .score(0.99F)
            .requiredScore(14F)
            .build()));

        FakeMailetConfig mailetConfig = FakeMailetConfig.builder()
            .setProperty("rewriteSubject", "true")
            .build();

        mailet = new RspamdScanner(rspamdHttpClient, configuration);

        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .addToRecipient("user1@exemple.com")
                .addFrom("sender@exemple.com")
                .setSubject(INIT_SUBJECT)
                .setText("Please!")
                .build())
            .build();

        mailet.init(mailetConfig);
        mailet.service(mail);

        assertThat(mail.getMessage().getSubject()).isEqualTo(INIT_SUBJECT);
    }

    @Test
    void shouldSendMailToSpamProcessorWhenMailHasAVirusAndConfigVirusProcessor() throws Exception {
        FakeMailetConfig mailetConfig = FakeMailetConfig.builder()
            .setProperty("virusProcessor", "virus")
            .build();

        MimeMessage mimeMessage = MimeMessageUtil.mimeMessageFromStream(
            ClassLoader.getSystemResourceAsStream("mail/attachment/inlineVirusTextAttachment.eml"));

        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(mimeMessage)
            .build();

        when(rspamdHttpClient.checkV2(any(Mail.class)))
            .thenReturn(Mono.just(AnalysisResult.builder()
                .action(AnalysisResult.Action.REJECT)
                .score(15F)
                .requiredScore(14F)
                .hasVirus(true)
                .build()));

        mailet.init(mailetConfig);
        mailet.service(mail);

        assertThat(mail.getState()).isEqualTo("virus");
    }

    @Test
    void shouldNotSendMailToVirusProcessorWhenMailHasNoVirus() throws Exception {
        FakeMailetConfig mailetConfig = FakeMailetConfig.builder()
            .setProperty("virusProcessor", "virus")
            .build();

        MimeMessage mimeMessage = MimeMessageUtil.mimeMessageFromStream(
            ClassLoader.getSystemResourceAsStream("mail/attachment/inlineNonVirusTextAttachment.eml"));

        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(mimeMessage)
            .build();

        mailet.init(mailetConfig);
        mailet.service(mail);

        assertThat(mail.getState()).isNull();
    }

    @Test
    void shouldNotSendMailToVirusProcessorWhenMailHasAVirusByDefault() throws Exception {
        FakeMailetConfig mailetConfig = FakeMailetConfig.builder().build();
        MimeMessage mimeMessage = MimeMessageUtil.mimeMessageFromStream(
            ClassLoader.getSystemResourceAsStream("mail/attachment/inlineVirusTextAttachment.eml"));

        Mail mail = FakeMail.builder()
            .name("name")
            .recipient("user1@exemple.com")
            .mimeMessage(mimeMessage)
            .build();

        mailet.init(mailetConfig);
        mailet.service(mail);

        assertThat(mail.getState()).isNull();
    }

    @Nested
    class PerUser {
        @Test
        void shouldPositionPerUserHeaders() throws Exception {
            RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
            RspamdClientConfiguration configuration = mock(RspamdClientConfiguration.class);
            when(configuration.usePerUserBayes()).thenReturn(true);
            when(rspamdHttpClient.checkV2(any(Mail.class), eq(RspamdHttpClient.Options.forUser(Username.of("user1@exemple.com")))))
                .thenReturn(Mono.just(AnalysisResult.builder()
                    .action(AnalysisResult.Action.NO_ACTION)
                    .score(1.1F)
                    .requiredScore(14F)
                    .build()));
            when(rspamdHttpClient.checkV2(any(Mail.class), eq(RspamdHttpClient.Options.forUser(Username.of("user2@exemple.com")))))
                .thenReturn(Mono.just(AnalysisResult.builder()
                    .action(AnalysisResult.Action.ADD_HEADER)
                    .score(12.1F)
                    .requiredScore(14F)
                    .build()));

            mailet = new RspamdScanner(rspamdHttpClient, configuration);

            mailet.init(FakeMailetConfig.builder()
                .setProperty("virusProcessor", "virus")
                .setProperty("rejectSpamProcessor", "spam")
                .build());

            Mail mail = FakeMail.builder()
                .name("name")
                .recipients("user1@exemple.com", "user2@exemple.com")
                .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                    .addToRecipient("user1@exemple.com")
                    .addFrom("sender@exemple.com")
                    .setSubject(INIT_SUBJECT)
                    .setText("Please!")
                    .build())
                .build();

            mailet.service(mail);

            Collection<PerRecipientHeaders.Header> headersForRecipient1 = mail.getPerRecipientSpecificHeaders()
                .getHeadersForRecipient(new MailAddress("user1@exemple.com"));
            assertThat(headersForRecipient1.stream()
                .filter(header -> header.getName().equals(RspamdScanner.FLAG_MAIL.asString()))
                .filter(header -> header.getValue().startsWith("NO"))
                .findAny())
                .isPresent();

            Collection<PerRecipientHeaders.Header> headersForRecipient2 = mail.getPerRecipientSpecificHeaders()
                .getHeadersForRecipient(new MailAddress("user2@exemple.com"));
            assertThat(headersForRecipient2.stream()
                .filter(header -> header.getName().equals(RspamdScanner.FLAG_MAIL.asString()))
                .filter(header -> header.getValue().startsWith("YES"))
                .findAny())
                .isPresent();
        }

        @Test
        void shouldPerformPartialRejects() throws Exception {
            RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
            RspamdClientConfiguration configuration = mock(RspamdClientConfiguration.class);
            when(configuration.usePerUserBayes()).thenReturn(true);
            when(rspamdHttpClient.checkV2(any(Mail.class), eq(RspamdHttpClient.Options.forUser(Username.of("user1@exemple.com")))))
                .thenReturn(Mono.just(AnalysisResult.builder()
                    .action(AnalysisResult.Action.NO_ACTION)
                    .score(12.1F)
                    .requiredScore(14F)
                    .build()));
            when(rspamdHttpClient.checkV2(any(Mail.class), eq(RspamdHttpClient.Options.forUser(Username.of("user2@exemple.com")))))
                .thenReturn(Mono.just(AnalysisResult.builder()
                    .action(AnalysisResult.Action.REJECT)
                    .score(12.1F)
                    .requiredScore(14F)
                    .build()));

            mailet = new RspamdScanner(rspamdHttpClient, configuration);

            FakeMailContext mailetContext = FakeMailContext.defaultContext();
            mailet.init(FakeMailetConfig.builder()
                .setProperty("virusProcessor", "virus")
                .setProperty("rejectSpamProcessor", "spam")
                .mailetContext(mailetContext)
                .build());

            Mail mail = FakeMail.builder()
                .name("name")
                .recipients("user1@exemple.com", "user2@exemple.com")
                .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                    .addToRecipient("user1@exemple.com")
                    .addFrom("sender@exemple.com")
                    .setSubject(INIT_SUBJECT)
                    .setText("Please!")
                    .build())
                .build();

            mailet.service(mail);

            assertThat(mail.getRecipients())
                .containsOnly(new MailAddress("user1@exemple.com"));

            assertThat(mailetContext.getSentMails().get(0).getState()).isEqualTo("spam");
            assertThat(mailetContext.getSentMails().get(0).getRecipients()).containsOnly(new MailAddress("user2@exemple.com"));
        }

        @Test
        void shouldPerformPartialVirus() throws Exception {
            RspamdHttpClient rspamdHttpClient = mock(RspamdHttpClient.class);
            RspamdClientConfiguration configuration = mock(RspamdClientConfiguration.class);
            when(configuration.usePerUserBayes()).thenReturn(true);
            when(rspamdHttpClient.checkV2(any(Mail.class), eq(RspamdHttpClient.Options.forUser(Username.of("user1@exemple.com")))))
                .thenReturn(Mono.just(AnalysisResult.builder()
                    .action(AnalysisResult.Action.NO_ACTION)
                    .score(12.1F)
                    .requiredScore(14F)
                    .build()));
            when(rspamdHttpClient.checkV2(any(Mail.class), eq(RspamdHttpClient.Options.forUser(Username.of("user2@exemple.com")))))
                .thenReturn(Mono.just(AnalysisResult.builder()
                    .action(AnalysisResult.Action.NO_ACTION)
                    .score(12.1F)
                    .requiredScore(14F)
                    .hasVirus(true)
                    .build()));

            mailet = new RspamdScanner(rspamdHttpClient, configuration);

            FakeMailContext mailetContext = FakeMailContext.defaultContext();
            mailet.init(FakeMailetConfig.builder()
                .setProperty("virusProcessor", "virus")
                .setProperty("rejectSpamProcessor", "spam")
                .mailetContext(mailetContext)
                .build());

            Mail mail = FakeMail.builder()
                .name("name")
                .recipients("user1@exemple.com", "user2@exemple.com")
                .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                    .addToRecipient("user1@exemple.com")
                    .addFrom("sender@exemple.com")
                    .setSubject(INIT_SUBJECT)
                    .setText("Please!")
                    .build())
                .build();

            mailet.service(mail);

            assertThat(mail.getRecipients())
                .containsOnly(new MailAddress("user1@exemple.com"));

            assertThat(mailetContext.getSentMails().get(0).getState()).isEqualTo("virus");
            assertThat(mailetContext.getSentMails().get(0).getRecipients()).containsOnly(new MailAddress("user2@exemple.com"));
        }
    }
}