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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import jakarta.mail.BodyPart;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;

import org.apache.commons.io.IOUtils;
import org.apache.james.core.builder.MimeMessageBuilder;
import org.apache.james.junit.TemporaryFolderExtension;
import org.apache.james.junit.TemporaryFolderExtension.TemporaryFolder;
import org.apache.james.transport.mailets.StripAttachment.OutputFileName;
import org.apache.james.util.ClassLoaderUtils;
import org.apache.james.util.MimeMessageUtil;
import org.apache.mailet.AttributeName;
import org.apache.mailet.AttributeUtils;
import org.apache.mailet.AttributeValue;
import org.apache.mailet.Mail;
import org.apache.mailet.Mailet;
import org.apache.mailet.MailetException;
import org.apache.mailet.base.test.FakeMail;
import org.apache.mailet.base.test.FakeMailetConfig;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.github.fge.lambdas.consumers.ConsumerChainer;
import com.google.common.collect.ImmutableMap;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

@ExtendWith(TemporaryFolderExtension.class)
class StripAttachmentTest {

    @SuppressWarnings("unchecked")
    private static Class<Collection<AttributeValue<String>>> COLLECTION_STRING_CLASS = (Class<Collection<AttributeValue<String>>>) (Object) Collection.class;
    @SuppressWarnings("unchecked")
    private static Class<Map<String, AttributeValue<?>>> MAP_STRING_BYTES_CLASS = (Class<Map<String, AttributeValue<?>>>) (Object) Map.class;

    private static final String EXPECTED_ATTACHMENT_CONTENT = "#¤ãàé";
    private static final String EXPECTED_ATTACHMENT_CONTENT_2 = "Content 2";
    private static final Optional<String> ABSENT_MIME_TYPE = Optional.empty();
    private static final String CONTENT_TRANSFER_ENCODING_VALUE = "8bit";

    private static final String CONTENT_TRANSFER_ENCODING = "Content-Transfer-Encoding";
    private static final String CONTENT_TYPE = "Content-Type";
    private static final String CONTENT_TYPE_DEFAULT = "application/octet-stream; charset=utf-8";
    private static final String TEXT_CALENDAR_CHARSET_UTF_8 = "text/calendar; charset=utf-8";
    private static final String TEXT_HTML_CHARSET_UTF_8 = "text/html; charset=utf-8";

    private static final MimeMessageBuilder.Header[] TEXT_HEADERS = {
        new MimeMessageBuilder.Header(CONTENT_TRANSFER_ENCODING, CONTENT_TRANSFER_ENCODING_VALUE),
        new MimeMessageBuilder.Header(CONTENT_TYPE, CONTENT_TYPE_DEFAULT)
    };

    private static final MimeMessageBuilder.Header[] HTML_HEADERS = {
        new MimeMessageBuilder.Header(CONTENT_TRANSFER_ENCODING, CONTENT_TRANSFER_ENCODING_VALUE),
        new MimeMessageBuilder.Header(CONTENT_TYPE, TEXT_HTML_CHARSET_UTF_8)
    };

    private static final MimeMessageBuilder.Header[] CALENDAR_HEADERS = {
        new MimeMessageBuilder.Header(CONTENT_TRANSFER_ENCODING, CONTENT_TRANSFER_ENCODING_VALUE),
        new MimeMessageBuilder.Header(CONTENT_TYPE, TEXT_CALENDAR_CHARSET_UTF_8)
    };

    @Test
    void serviceShouldNotModifyMailWhenNotMultipart(TemporaryFolder temporaryFolder) throws Exception, IOException {
        Mailet mailet = initMailet(temporaryFolder);
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .setSubject("test")
            .setText("simple text");

        MimeMessageBuilder expectedMessage = MimeMessageBuilder.mimeMessageBuilder()
            .setSubject("test")
            .setText("simple text");

        Mail mail = FakeMail.fromMessage(message);
        Mail expectedMail = FakeMail.fromMessage(expectedMessage);

        mailet.service(mail);

        assertThat(mail)
            .usingRecursiveComparison()
            .ignoringFields("msg")
            .isEqualTo(expectedMail);
        assertThat(mail.getMessage().getContent()).isEqualTo("simple text");
    }
    
    @Test
    void serviceShouldSaveAttachmentInAFolderWhenPatternMatch(TemporaryFolder temporaryFolder) throws Exception {
        Mailet mailet = initMailet(temporaryFolder);

        String expectedAttachmentContent = EXPECTED_ATTACHMENT_CONTENT;
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .data("simple text"),
                createAttachmentBodyPart(expectedAttachmentContent, "10.tmp", TEXT_HEADERS),
                createAttachmentBodyPart("\u0014£áâä", "temp.zip", TEXT_HEADERS));

        Mail mail = FakeMail.fromMessage(message);

        mailet.service(mail);

        Optional<Collection<AttributeValue<String>>> savedAttachments = AttributeUtils.getValueAndCastFromMail(mail, StripAttachment.SAVED_ATTACHMENTS, COLLECTION_STRING_CLASS);
        assertThat(savedAttachments)
            .isPresent()
            .hasValueSatisfying(attachments -> {
                assertThat(attachments).hasSize(1);

                String attachmentFilename = attachments.iterator().next().value();
                assertThat(new File(temporaryFolder.getFolderPath() + attachmentFilename)).hasContent(expectedAttachmentContent);
            });
    }

    @Test
    void serviceShouldLeaveAWritableMessageWhenAllPartsAreRemoved() throws Exception {
        Mailet mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "all")
            .setProperty("pattern", ".*")
            .build());

        Mail mail = FakeMail.fromMessage(MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder().data("simple text"),
                createAttachmentBodyPart("content", "virus.exe", TEXT_HEADERS)));

        mailet.service(mail);

        assertThatCode(() -> mail.getMessage().writeTo(new ByteArrayOutputStream()))
            .doesNotThrowAnyException();
    }

    @Test
    void serviceShouldRemoveNestedMultipartWhenAllItsPartsAreRemoved() throws Exception {
        Mailet mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("mimeType", "text/html")
            .setProperty("pattern", ".*\\.txt")
            .build());

        MimeMessage message = MimeMessageUtil.mimeMessageFromString("From: sender@example.com\r\n" +
            "MIME-Version: 1.0\r\n" +
            "Content-Type: multipart/mixed; boundary=\"outer\"\r\n" +
            "\r\n" +
            "--outer\r\n" +
            "Content-Type: multipart/alternative; boundary=\"inner\"\r\n" +
            "\r\n" +
            "--inner\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Disposition: attachment; filename=\"hello.txt\"\r\n" +
            "\r\n" +
            "hello\r\n" +
            "--inner\r\n" +
            "Content-Type: text/html\r\n" +
            "\r\n" +
            "<p>hello</p>\r\n" +
            "--inner--\r\n" +
            "--outer\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Disposition: attachment; filename=\"kept.pdf\"\r\n" +
            "\r\n" +
            "kept\r\n" +
            "--outer--\r\n");
        Mail mail = FakeMail.from(message);

        mailet.service(mail);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertThatCode(() -> mail.getMessage().writeTo(output))
            .doesNotThrowAnyException();
        assertThat(output.toString(StandardCharsets.UTF_8))
            .doesNotContain("multipart/alternative")
            .contains("kept");
    }

    private static final String MALFORMED_TOP_CONTENT_TYPE_MESSAGE = "Content-Type: multipart/mixed; boundary=x; =y\r\n" +
        "\r\n" +
        "--x\r\n" +
        "Content-Type: application/octet-stream\r\n" +
        "Content-Disposition: attachment; filename=\"report.exe\"\r\n" +
        "\r\n" +
        "PAYLOAD\r\n" +
        "--x--\r\n";

    private static final String MALFORMED_NESTED_CONTENT_TYPE_MESSAGE = "Content-Type: multipart/mixed; boundary=outer\r\n" +
        "\r\n" +
        "--outer\r\n" +
        "Content-Type: multipart/related; boundary=inner; =y\r\n" +
        "\r\n" +
        "--inner\r\n" +
        "Content-Type: text/plain\r\n" +
        "\r\n" +
        "nested\r\n" +
        "--inner--\r\n" +
        "--outer\r\n" +
        "Content-Type: application/octet-stream\r\n" +
        "Content-Disposition: attachment; filename=\"report.exe\"\r\n" +
        "\r\n" +
        "PAYLOAD\r\n" +
        "--outer--\r\n";

    @Test
    void serviceShouldFailWhenRemovalIsConfiguredAndTheTopContentTypeHasAMalformedParameter() throws Exception {
        Mailet mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "all")
            .setProperty("pattern", ".*")
            .build());
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(MALFORMED_TOP_CONTENT_TYPE_MESSAGE));

        assertThatThrownBy(() -> mailet.service(mail))
            .isInstanceOf(MailetException.class);
    }

    @Test
    void serviceShouldFailWhenRemovalIsConfiguredAndANestedContentTypeHasAMalformedParameter() throws Exception {
        Mailet mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "all")
            .setProperty("pattern", ".*")
            .build());
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(MALFORMED_NESTED_CONTENT_TYPE_MESSAGE));

        assertThatThrownBy(() -> mailet.service(mail))
            .isInstanceOf(MailetException.class);
    }

    @Test
    void serviceShouldStillCollectOtherPartsWhenNoRemovalIsConfiguredAndANestedContentTypeHasAMalformedParameter() throws Exception {
        Mailet mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "no")
            .setProperty("pattern", ".*")
            .setProperty("attribute", "my.attribute")
            .build());
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(MALFORMED_NESTED_CONTENT_TYPE_MESSAGE));

        mailet.service(mail);

        assertThat(mail.getAttribute(AttributeName.of("my.attribute"))).isPresent();
    }

    @Test
    void serviceShouldNotLogAnErrorWhenNoRemovalIsConfiguredAndTheContentTypeIsMalformed() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(StripAttachment.class);
        ListAppender<ILoggingEvent> listAppender = new ListAppender<>();
        listAppender.start();
        logger.addAppender(listAppender);

        try {
            Mailet mailet = new StripAttachment();
            mailet.init(FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "no")
                .setProperty("pattern", ".*")
                .build());
            // The ';' separating the parameters is missing
            Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString("Content-Type: multipart/report; boundary=\"---PART-BREAK\"\r\n" +
                "\treport-type=disposition-notification\r\n" +
                "\r\n" +
                "-----PART-BREAK\r\n" +
                "Content-Type: text/plain\r\n" +
                "\r\n" +
                "displayed\r\n" +
                "-----PART-BREAK--\r\n"));

            mailet.service(mail);

            assertThat(listAppender.list)
                .filteredOn(event -> event.getLevel().equals(Level.ERROR))
                .isEmpty();
        } finally {
            logger.detachAppender(listAppender);
        }
    }

    @Test
    void serviceShouldDropNestedMultipartThatHasNoPartInTheInput() throws Exception {
        Mailet mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "all")
            .setProperty("pattern", ".*")
            .build());

        MimeMessage message = MimeMessageUtil.mimeMessageFromString("From: sender@example.com\r\n" +
            "MIME-Version: 1.0\r\n" +
            "Content-Type: multipart/mixed; boundary=\"outer\"\r\n" +
            "\r\n" +
            "--outer\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Disposition: attachment; filename=\"a.txt\"\r\n" +
            "\r\n" +
            "hello\r\n" +
            "--outer\r\n" +
            "Content-Type: multipart/related; boundary=\"zz\"\r\n" +
            "\r\n" +
            "--zz\r\n" +
            "Content-Type: text/plain\r\n" +
            "--outer--\r\n");
        Mail mail = FakeMail.from(message);

        mailet.service(mail);

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertThatCode(() -> mail.getMessage().writeTo(output))
            .doesNotThrowAnyException();
        assertThat(output.toString(StandardCharsets.UTF_8))
            .doesNotContain("a.txt");
    }

    @Test
    void serviceShouldRemoveWhenMimeTypeMatches() throws Exception {
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("mimeType", "text/calendar")
                .setProperty("remove", "matched")
                .build();
        Mailet mailet = new StripAttachment();
        mailet.init(mci);

        String expectedFileName = "10.ical";
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .data("simple text"),
                createAttachmentBodyPart("content", expectedFileName, CALENDAR_HEADERS),
                createAttachmentBodyPart("other content", "11.ical", TEXT_HEADERS),
                createAttachmentBodyPart("<p>html</p>", "index.html", HTML_HEADERS));


        Mail mail = FakeMail.fromMessage(message);

        mailet.service(mail);

        Optional<Collection<AttributeValue<String>>> removedAttachments = AttributeUtils.getValueAndCastFromMail(mail, StripAttachment.REMOVED_ATTACHMENTS, COLLECTION_STRING_CLASS);
        assertThat(removedAttachments)
            .isPresent()
            .hasValueSatisfying(attachments ->
                assertThat(attachments).containsOnly(AttributeValue.of(expectedFileName)));
    }

    private MimeMessageBuilder.BodyPartBuilder createAttachmentBodyPart(String body, String fileName, MimeMessageBuilder.Header... headers) {
        return MimeMessageBuilder.bodyPartBuilder()
            .data(body)
            .addHeaders(headers)
            .disposition(MimeBodyPart.ATTACHMENT)
            .filename(fileName);
    }

    @Test
    void serviceShouldSaveAttachmentInAFolderWhenNotPatternDoesntMatch(TemporaryFolder temporaryFolder) throws Exception {
        Mailet mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("directory", temporaryFolder.getFolderPath())
                .setProperty("remove", "all")
                .setProperty("notpattern", "^(winmail\\.dat$)")
                .build();
        mailet.init(mci);

        String expectedAttachmentContent = EXPECTED_ATTACHMENT_CONTENT;
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .data("simple text"),
                createAttachmentBodyPart(expectedAttachmentContent, "temp_filname.tmp", TEXT_HEADERS),
                createAttachmentBodyPart("\u0014£áâä", "winmail.dat", TEXT_HEADERS));

        Mail mail = FakeMail.fromMessage(message);

        mailet.service(mail);

        Optional<Collection<AttributeValue<String>>> savedAttachments = AttributeUtils.getValueAndCastFromMail(mail, StripAttachment.SAVED_ATTACHMENTS, COLLECTION_STRING_CLASS);
        assertThat(savedAttachments)
            .isPresent()
            .hasValueSatisfying(attachments -> {
                assertThat(attachments).hasSize(2);

                String attachmentFilename = retrieveFilenameStartingWith(attachments, "temp_filname");
                assertThat(attachmentFilename).isNotNull();
                assertThat(new File(temporaryFolder.getFolderPath() + attachmentFilename)).hasContent(expectedAttachmentContent);
            });
    }

    private String retrieveFilenameStartingWith(Collection<AttributeValue<String>> savedAttachments, String filename) {
        return savedAttachments.stream()
                .map(AttributeValue::value)
                .filter(attachmentFilename -> attachmentFilename.startsWith(filename))
                .findFirst()
                .get();
    }

    @Test
    void serviceShouldDecodeFilenameAndSaveAttachmentInAFolderWhenPatternMatchAndDecodeFilenameTrue(TemporaryFolder temporaryFolder) throws Exception {
        Mailet mailet = initMailet(temporaryFolder);

        String expectedAttachmentContent = EXPECTED_ATTACHMENT_CONTENT;
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .data("simple text"),
                createAttachmentBodyPart(expectedAttachmentContent,
                    "=?iso-8859-15?Q?=E9_++++Pubblicit=E0_=E9_vietata____Milano9052.tmp?=", TEXT_HEADERS),
                createAttachmentBodyPart("\u0014£áâä", "temp.zip", TEXT_HEADERS));

        Mail mail = FakeMail.fromMessage(message);

        mailet.service(mail);

        Optional<Collection<AttributeValue<String>>> savedAttachments = AttributeUtils.getValueAndCastFromMail(mail, StripAttachment.SAVED_ATTACHMENTS, COLLECTION_STRING_CLASS);
        assertThat(savedAttachments)
            .isPresent()
            .hasValueSatisfying(attachments -> {
                assertThat(attachments).hasSize(1);

                String name = attachments.iterator().next().value();

                assertThat(name.startsWith("e_Pubblicita_e_vietata_Milano9052")).isTrue();

                assertThat(new File(temporaryFolder.getFolderPath() + name)).hasContent(expectedAttachmentContent);
            });

    }

    @Test
    void serviceShouldSaveFilenameAttachmentAndFileContentInCustomAttribute(TemporaryFolder temporaryFolder) throws Exception {
        StripAttachment mailet = new StripAttachment();

        String customAttribute = "my.custom.attribute";
        FakeMailetConfig mci = FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("directory", temporaryFolder.getFolderPath())
            .setProperty("pattern", ".*\\.tmp")
            .setProperty("attribute", customAttribute)
            .build();
        mailet.init(mci);

        String expectedKey = "10.tmp";
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .data("simple text"),
                createAttachmentBodyPart(EXPECTED_ATTACHMENT_CONTENT, expectedKey, TEXT_HEADERS),
                createAttachmentBodyPart("\u0014£áâä", "temp.zip", TEXT_HEADERS));

        Mail mail = FakeMail.fromMessage(message);

        mailet.service(mail);

        Optional<Map<String, AttributeValue<?>>> savedValue = AttributeUtils.getValueAndCastFromMail(mail, AttributeName.of(customAttribute), MAP_STRING_BYTES_CLASS);
        ConsumerChainer<Map<String, AttributeValue<?>>> assertValue = Throwing.consumer(saved -> {
            assertThat(saved)
                .hasSize(1)
                .containsKeys(expectedKey);

            MimeBodyPart savedBodyPart = new MimeBodyPart(new ByteArrayInputStream((byte[]) saved.get(expectedKey).getValue()));
            String content = IOUtils.toString(savedBodyPart.getInputStream(), StandardCharsets.UTF_8);
            assertThat(content).isEqualTo(EXPECTED_ATTACHMENT_CONTENT);
        });
        assertThat(savedValue)
            .isPresent()
            .hasValueSatisfying(assertValue.sneakyThrow());
    }

    @Test
    void serviceShouldHandleAttachmentWithDuplicatedNames(TemporaryFolder temporaryFolder) throws Exception {
        StripAttachment mailet = new StripAttachment();

        String customAttribute = "my.custom.attribute";
        FakeMailetConfig mci = FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("directory", temporaryFolder.getFolderPath())
            .setProperty("pattern", ".*\\.tmp")
            .setProperty("attribute", customAttribute)
            .build();
        mailet.init(mci);

        String expectedKey = "10.tmp";
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .data("simple text"),
                createAttachmentBodyPart(EXPECTED_ATTACHMENT_CONTENT, expectedKey, TEXT_HEADERS),
                createAttachmentBodyPart(EXPECTED_ATTACHMENT_CONTENT_2, expectedKey, TEXT_HEADERS));

        Mail mail = FakeMail.fromMessage(message);

        mailet.service(mail);

        Optional<Map<String, AttributeValue<?>>> savedValue = AttributeUtils.getValueAndCastFromMail(mail, AttributeName.of(customAttribute), MAP_STRING_BYTES_CLASS);
        ConsumerChainer<Map<String, AttributeValue<?>>> assertValue = Throwing.consumer(saved -> {
            assertThat(saved)
                .hasSize(2)
                .containsKeys(expectedKey, "10-1.tmp");

            MimeBodyPart savedBodyPart = new MimeBodyPart(new ByteArrayInputStream((byte[]) saved.get(expectedKey).getValue()));
            String content = IOUtils.toString(savedBodyPart.getInputStream(), StandardCharsets.UTF_8);
            assertThat(content).isEqualTo(EXPECTED_ATTACHMENT_CONTENT);

            MimeBodyPart secondSavedBodyPart = new MimeBodyPart(new ByteArrayInputStream((byte[]) saved.get("10-1.tmp").getValue()));
            String secondContent = IOUtils.toString(secondSavedBodyPart.getInputStream(), StandardCharsets.UTF_8);
            assertThat(secondContent).isEqualTo(EXPECTED_ATTACHMENT_CONTENT_2);
        });
        assertThat(savedValue)
            .isPresent()
            .hasValueSatisfying(assertValue.sneakyThrow());
    }

    @Test
    void serviceShouldKeepEveryCalendarPartWhenNamesAreDuplicated() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("mimeType", "text/calendar")
            .setProperty("attribute", "rawIcalendar")
            .build());

        String raw = "Content-Type: multipart/mixed; boundary=\"outer\"\r\n\r\n"
            + "--outer\r\n"
            + "Content-Type: text/calendar; method=REQUEST; name=\"invite.ics\"\r\n\r\n"
            + "BEGIN:VCALENDAR\r\nUID:first\r\nEND:VCALENDAR\r\n"
            + "--outer\r\n"
            + "Content-Type: text/calendar; method=REQUEST; name=\"invite.ics\"\r\n\r\n"
            + "BEGIN:VCALENDAR\r\nUID:second\r\nEND:VCALENDAR\r\n"
            + "--outer--\r\n";
        Mail mail = FakeMail.builder()
            .name("mail")
            .mimeMessage(new MimeMessage(Session.getDefaultInstance(new Properties()),
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII))))
            .build();

        mailet.service(mail);

        assertThat(AttributeUtils.getValueAndCastFromMail(mail, AttributeName.of("rawIcalendar"), MAP_STRING_BYTES_CLASS))
            .hasValueSatisfying(map -> assertThat(map).containsOnlyKeys("invite.ics", "invite-1.ics"));
    }

    private static String nestedMessage(int depth) {
        StringBuilder message = new StringBuilder("Subject: deep\r\nMIME-Version: 1.0\r\n");
        for (int i = 0; i < depth; i++) {
            message.append("Content-Type: multipart/mixed; boundary=b").append(i)
                .append("\r\n\r\n--b").append(i).append("\r\n");
        }
        message.append("Content-Type: text/plain\r\nContent-Disposition: attachment; filename=\"deep.txt\"\r\n\r\nhello\r\n");
        for (int i = depth - 1; i >= 0; i--) {
            message.append("--b").append(i).append("--\r\n");
        }
        return message.toString();
    }

    @Test
    void serviceShouldFailWhenRemovalIsConfiguredAndMultipartsAreDeeplyNested() throws Exception {
        Mailet mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("pattern", ".*")
            .build());
        String message = nestedMessage(10_000);
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(message));

        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertThatThrownBy(() -> mailet.service(mail)).isInstanceOf(MailetException.class));
        assertThat(MimeMessageUtil.asString(mail.getMessage())).isEqualTo(message);
    }

    @Test
    void serviceShouldStillCollectOtherPartsWhenNoRemovalIsConfiguredAndMultipartsAreDeeplyNested() throws Exception {
        Mailet mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "no")
            .setProperty("pattern", ".*")
            .setProperty("attribute", "my.attribute")
            .build());
        String deepMessage = nestedMessage(10_000);
        String message = "Content-Type: multipart/mixed; boundary=top\r\n\r\n" +
            "--top\r\n" +
            deepMessage.substring(deepMessage.indexOf("Content-Type")) +
            "--top\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Disposition: attachment; filename=\"sibling.txt\"\r\n\r\n" +
            "hello\r\n" +
            "--top--\r\n";
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(message));

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> mailet.service(mail));

        assertThat(AttributeUtils.getValueAndCastFromMail(mail, AttributeName.of("my.attribute"), MAP_STRING_BYTES_CLASS))
            .hasValueSatisfying(map -> assertThat(map).containsOnlyKeys("sibling.txt"));
        assertThat(MimeMessageUtil.asString(mail.getMessage())).isEqualTo(message);
    }

    @Test
    void serviceShouldStillRemoveAttachmentsOfReasonablyNestedMultiparts() throws Exception {
        Mailet mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("pattern", ".*")
            .build());
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(nestedMessage(32)));

        mailet.service(mail);

        assertThat(MimeMessageUtil.asString(mail.getMessage())).doesNotContain("deep.txt");
    }

    @Test
    void serviceShouldStoreManyPartsWithTheSameNameInLinearTime() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("mimeType", "text/calendar")
            .setProperty("attribute", "rawIcalendar")
            .build());

        int partCount = 10_000;
        String raw = "Content-Type: multipart/mixed; boundary=\"outer\"\r\n\r\n"
            + ("--outer\r\n"
            + "Content-Type: text/calendar; method=REQUEST; name=\"invite.ics\"\r\n\r\n"
            + "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n").repeat(partCount)
            + "--outer--\r\n";
        Mail mail = FakeMail.builder()
            .name("mail")
            .mimeMessage(new MimeMessage(Session.getDefaultInstance(new Properties()),
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII))))
            .build();

        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> mailet.service(mail));

        assertThat(AttributeUtils.getValueAndCastFromMail(mail, AttributeName.of("rawIcalendar"), MAP_STRING_BYTES_CLASS))
            .hasValueSatisfying(map -> assertThat(map).hasSize(partCount).containsKey("invite-9999.ics"));
    }

    @Test
    void serviceShouldKeepTheStructureOfMultipartsWithoutBoundaryParameter(TemporaryFolder temporaryFolder) throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("pattern", ".*\\.ics")
            .setProperty("directory", temporaryFolder.getFolderPath())
            .build());

        String raw = "Content-Type: multipart/mixed\r\n\r\n"
            + "--outer\r\n"
            + "Content-Type: multipart/alternative\r\n\r\n"
            + "--inner\r\n"
            + "Content-Type: text/plain\r\n\r\n"
            + "text\r\n"
            + "--inner--\r\n"
            + "--outer\r\n"
            + "Content-Type: text/calendar\r\n"
            + "Content-Disposition: attachment; filename=\"invite.ics\"\r\n\r\n"
            + "BEGIN:VCALENDAR\r\n"
            + "--outer--\r\n";
        Session session = Session.getDefaultInstance(new Properties());
        Mail mail = FakeMail.builder()
            .name("mail")
            .mimeMessage(new MimeMessage(session, new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII))))
            .build();

        mailet.service(mail);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        mail.getMessage().writeTo(out);
        MimeMessage reparsed = new MimeMessage(session, new ByteArrayInputStream(out.toByteArray()));
        MimeMultipart mixed = (MimeMultipart) reparsed.getContent();
        assertThat(mixed.getCount()).isEqualTo(1);
        MimeMultipart alternative = (MimeMultipart) mixed.getBodyPart(0).getContent();
        assertThat(alternative.getCount()).isEqualTo(1);
        // The line break before a boundary delimiter belongs to the delimiter (RFC 2046)
        assertThat(alternative.getBodyPart(0).getContent()).isEqualTo("text");
    }

    @Test
    void serviceShouldStripAttachmentsNextToATextPartInAnUnknownCharset(TemporaryFolder temporaryFolder) throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("pattern", ".*\\.ics")
            .setProperty("directory", temporaryFolder.getFolderPath())
            .build());

        String raw = "Content-Type: multipart/mixed; boundary=\"outer\"\r\n\r\n"
            + "--outer\r\n"
            + "Content-Type: text/plain; charset=unknown-8bit\r\n\r\n"
            + "text\r\n"
            + "--outer\r\n"
            + "Content-Type: text/calendar\r\n"
            + "Content-Disposition: attachment; filename=\"invite.ics\"\r\n\r\n"
            + "BEGIN:VCALENDAR\r\n"
            + "--outer--\r\n";
        Session session = Session.getDefaultInstance(new Properties());
        Mail mail = FakeMail.builder()
            .name("mail")
            .mimeMessage(new MimeMessage(session, new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII))))
            .build();

        mailet.service(mail);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        mail.getMessage().writeTo(out);
        MimeMessage reparsed = new MimeMessage(session, new ByteArrayInputStream(out.toByteArray()));
        MimeMultipart mixed = (MimeMultipart) reparsed.getContent();
        assertThat(mixed.getCount()).isEqualTo(1);
        assertThat(mixed.getBodyPart(0).getContentType()).startsWith("text/plain");
    }

    @Test
    void uniqueKeyShouldReturnTheFileNameWhenUnused() {
        assertThat(StripAttachment.uniqueKey(ImmutableMap.of("other.ics", 1), "invite.ics"))
            .isEqualTo("invite.ics");
    }

    @Test
    void uniqueKeyShouldInsertACounterBeforeTheExtension() {
        assertThat(StripAttachment.uniqueKey(ImmutableMap.of("invite.ics", 1, "invite-1.ics", 2), "invite.ics"))
            .isEqualTo("invite-2.ics");
    }

    @Test
    void uniqueKeyShouldAppendACounterWhenNoExtension() {
        assertThat(StripAttachment.uniqueKey(ImmutableMap.of("invite", 1), "invite"))
            .isEqualTo("invite-1");
    }

    @Test
    void serviceShouldHandleFilenameWithSpace(TemporaryFolder temporaryFolder) throws Exception {
        StripAttachment mailet = new StripAttachment();

        String customAttribute = "my.custom.attribute";
        FakeMailetConfig mci = FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("directory", temporaryFolder.getFolderPath())
            .setProperty("pattern", ".*\\.pdf")
            .setProperty("attribute", customAttribute)
            .build();
        mailet.init(mci);

        String expectedKey = "Vietnam Airline.pdf";
        MimeMessage message = MimeMessageUtil.mimeMessageFromStream(ClassLoaderUtils.getSystemResourceAsSharedStream("mime/space.eml"));

        Mail mail = FakeMail.builder()
            .name("from-message-builder")
            .mimeMessage(message)
            .build();

        mailet.service(mail);

        Optional<Map<String, AttributeValue<?>>> savedValue = AttributeUtils.getValueAndCastFromMail(mail, AttributeName.of(customAttribute), MAP_STRING_BYTES_CLASS);
        ConsumerChainer<Map<String, AttributeValue<?>>> assertValue = Throwing.consumer(saved -> {
            assertThat(saved)
                .hasSize(1)
                .containsKeys(expectedKey);
        });
        assertThat(savedValue)
            .isPresent()
            .hasValueSatisfying(assertValue.sneakyThrow());
    }

    @Test
    void serviceShouldDecodeHeaderFilenames() throws Exception, IOException {
        StripAttachment mailet = new StripAttachment();

        String customAttribute = "my.custom.attribute";
        FakeMailetConfig mci = FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("pattern", ".*\\.tmp")
            .setProperty("attribute", customAttribute)
            .build();
        mailet.init(mci);

        String expectedKey = "invite.tmp";
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .data("simple text"),
                createAttachmentBodyPart(EXPECTED_ATTACHMENT_CONTENT, "=?US-ASCII?Q?" + expectedKey + "?=", TEXT_HEADERS));

        Mail mail = FakeMail.fromMessage(message);

        mailet.service(mail);

        Optional<Map<String, AttributeValue<?>>> savedValue = AttributeUtils.getValueAndCastFromMail(mail, AttributeName.of(customAttribute), MAP_STRING_BYTES_CLASS);
        ConsumerChainer<Map<String, AttributeValue<?>>> assertValue = Throwing.consumer(saved -> {
            assertThat(saved)
                    .hasSize(1)
                    .containsKeys(expectedKey);

            MimeBodyPart savedBodyPart = new MimeBodyPart(new ByteArrayInputStream((byte[]) saved.get(expectedKey).getValue()));
            String content = IOUtils.toString(savedBodyPart.getInputStream(), StandardCharsets.UTF_8);
            assertThat(content).isEqualTo(EXPECTED_ATTACHMENT_CONTENT);
        });
        assertThat(savedValue)
            .isPresent()
            .hasValueSatisfying(assertValue.sneakyThrow());
    }

    @Test
    void initShouldThrowWhenPatternAndNotPatternAndMimeTypeAreNull() {
        Mailet mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .build();

        assertThatThrownBy(() -> mailet.init(mci))
            .isInstanceOf(MailetException.class)
            .hasMessage("At least one of 'pattern', 'notpattern' or 'mimeType' parameter should be provided.");
    }

    @Test
    void initShouldThrowWhenMimeTypeIsEmpty() {
        Mailet mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("mimeType", "")
                .build();

        assertThatThrownBy(() -> mailet.init(mci))
            .isInstanceOf(MailetException.class)
            .hasMessage("At least one of 'pattern', 'notpattern' or 'mimeType' parameter should be provided.");
    }

    @Test
    void initShouldWorkWhenPatternIsDefinedAndValid() throws Exception {
        Mailet mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("pattern", ".*\\.tmp")
                .build();

        mailet.init(mci);
    }

    @Test
    void initShouldWorkWhenNotPatternIsDefinedAndValid() throws Exception {
        Mailet mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("notpattern", ".*\\.tmp")
                .build();

        mailet.init(mci);
    }

    @Test
    void initShouldWorkWhenMimeTypeIsDefined() throws Exception {
        Mailet mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("mimeType", "text/calendar")
                .build();

        mailet.init(mci);
    }

    @Test
    void initShouldThrowWhenWrongPattern() {
        Mailet mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("pattern", ".****\\.tmp")
                .build();

        assertThatThrownBy(() -> mailet.init(mci))
            .isInstanceOf(MailetException.class)
            .hasMessage("Could not compile regex [.****\\.tmp].");
    }

    @Test
    void initShouldThrowWhenWrongNotPattern() {
        Mailet mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("notpattern", ".****\\.tmp")
                .build();

        assertThatThrownBy(() -> mailet.init(mci))
            .isInstanceOf(MailetException.class)
            .hasMessage("Could not compile regex [.****\\.tmp].");
    }

    @Test
    void initShouldThrowWhenRemoveParameterIsUnknown() {
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "unknown")
                .setProperty("pattern", ".*\\.tmp")
                .build();

        assertThatThrownBy(() -> mailet.init(mci))
            .isInstanceOf(MailetException.class)
            .hasMessage("Unknown remove parameter value 'unknown' waiting for 'matched', 'all' or 'no'.");
    }

    @Test
    void initShouldSetRemoveParameterWhenEqualsMatched() throws Exception {
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "matched")
                .setProperty("pattern", ".*\\.tmp")
                .build();

        mailet.init(mci);
        assertThat(mailet.removeAttachments).isEqualTo(StripAttachment.REMOVE_MATCHED);
    }

    @Test
    void initShouldSetRemoveParameterWhenEqualsAll() throws Exception {
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "all")
                .setProperty("pattern", ".*\\.tmp")
                .build();

        mailet.init(mci);
        assertThat(mailet.removeAttachments).isEqualTo(StripAttachment.REMOVE_ALL);
    }

    @Test
    void initShouldSetRemoveParameterWhenEqualsNo() throws Exception {
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "no")
                .setProperty("pattern", ".*\\.tmp")
                .build();

        mailet.init(mci);
        assertThat(mailet.removeAttachments).isEqualTo(StripAttachment.REMOVE_NONE);
    }

    @Test
    void initShouldSetRemoveParameterDefaultValueWhenNotGiven() throws Exception {
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("pattern", ".*\\.tmp")
                .build();

        mailet.init(mci);
        assertThat(mailet.removeAttachments).isEqualTo("no");
    }

    @Test
    void serviceShouldThrowWhenUnretrievableMessage(TemporaryFolder temporaryFolder) throws Exception {
        Mailet mailet = initMailet(temporaryFolder);
        
        Mail mail = mock(Mail.class);
        when(mail.getMessage())
            .thenThrow(new MessagingException("Test exception"));

        assertThatThrownBy(() -> mailet.service(mail))
            .isInstanceOf(MailetException.class)
            .hasMessage("Could not retrieve message from Mail object");
    }

    @Test
    void serviceShouldThrowWhenUnretrievableContentTypeMessage(TemporaryFolder temporaryFolder) throws Exception {
        Mailet mailet = initMailet(temporaryFolder);

        MimeMessage message = mock(MimeMessage.class);
        Mail mail = mock(Mail.class);
        when(mail.getMessage())
            .thenReturn(message);
        when(message.isMimeType("multipart/*"))
            .thenThrow(new MessagingException("Test exception"));

        assertThatThrownBy(() -> mailet.service(mail))
            .isInstanceOf(MailetException.class)
            .hasMessage("Could not retrieve contenttype of MimePart.");
    }

    @Test
    void getMailetInfoShouldReturn() {
        StripAttachment mailet = new StripAttachment();

        assertThat(mailet.getMailetInfo()).isEqualTo("StripAttachment");
    }

    @Test
    void processMultipartPartMessageShouldReturnFalseWhenPartIsNotMultipart() throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();
        Part part = new MimeBodyPart(new ByteArrayInputStream(new byte[0]));
        Mail mail = mock(Mail.class);
        //When
        boolean actual = mailet.processMultipartPartMessage(part, mail);
        //Then
        assertThat(actual).isFalse();
    }

    @Test
    void processMultipartPartMessageShouldReturnTrueWhenAtLeastOneMultipartShouldHaveBeenRemoved() throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "all")
                .setProperty("pattern", ".*")
                .build();
        mailet.init(mci);

        MimeMessage mimeMessage = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(MimeMessageBuilder.bodyPartBuilder()
                .filename("removeMe.tmp"))
            .build();
        Mail mail = mock(Mail.class);
        //When
        boolean actual = mailet.processMultipartPartMessage(mimeMessage, mail);
        //Then
        assertThat(actual).isTrue();
    }

    @Test
    void processMultipartPartMessageShouldReturnTrueWhenAtLeastOneMultipartShouldHaveBeenRemovedAndPartialRemove() throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "matched")
                .setProperty("pattern", ".*")
                .build();
        mailet.init(mci);

        MimeMessage mimeMessage = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(MimeMessageBuilder.bodyPartBuilder()
                .filename("removeMe.tmp"))
            .build();

        Mail mail = mock(Mail.class);
        //When
        boolean actual = mailet.processMultipartPartMessage(mimeMessage, mail);
        //Then
        assertThat(actual).isTrue();
    }

    @Test
    void processMultipartPartMessageShouldPutTwoPartsInDefaultAttributeWhenTwoPartsMatch(TemporaryFolder temporaryFolder) throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "matched")
                .setProperty("directory", temporaryFolder.getFolderPath())
                .setProperty("pattern", ".*")
                .build();
        mailet.init(mci);

        MimeMessage mimeMessage = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .filename("removeMe.tmp"),
                MimeMessageBuilder.bodyPartBuilder()
                    .filename("removeMe.tmp"))
            .build();

        Mail mail = FakeMail.builder().name("mail").build();
        //When
        boolean actual = mailet.processMultipartPartMessage(mimeMessage, mail);
        //Then
        assertThat(actual).isTrue();
        Optional<Collection<AttributeValue<String>>> removedAttachments = AttributeUtils.getValueAndCastFromMail(mail, StripAttachment.SAVED_ATTACHMENTS, COLLECTION_STRING_CLASS);
        assertThat(removedAttachments)
            .isPresent()
            .hasValueSatisfying(attachments ->
                    assertThat(attachments).hasSize(2));
    }

    @Test
    void processMultipartPartMessageShouldPutTwoPartsInCustomAttributeWhenTwoPartsMatch(TemporaryFolder temporaryFolder) throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();

        String customAttribute = "my.custom.attribute";
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "matched")
                .setProperty("directory", temporaryFolder.getFolderPath())
                .setProperty("pattern", ".*")
                .setProperty("attribute", customAttribute)
                .build();
        mailet.init(mci);

        MimeMessage mimeMessage = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .filename("removeMe1.tmp"),
                MimeMessageBuilder.bodyPartBuilder()
                    .filename("removeMe2.tmp"))
            .build();
        
        Mail mail = FakeMail.builder().name("mail").build();
        
        //When
        boolean actual = mailet.processMultipartPartMessage(mimeMessage, mail);
        
        //Then
        assertThat(actual).isTrue();
        Optional<Map<String,  AttributeValue<?>>> savedValue = AttributeUtils.getValueAndCastFromMail(mail, AttributeName.of(customAttribute), MAP_STRING_BYTES_CLASS);
        assertThat(savedValue)
                .isPresent()
                .hasValueSatisfying(saved ->
                    Assertions.assertThat(saved)
                            .hasSize(2));
    }

    @Test
    void processMultipartPartMessageShouldReturnTrueWhenAtLeastOneSubMultipartShouldHaveBeenRemoved() throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "all")
                .setProperty("pattern", ".*\\.tmp")
                .build();
        mailet.init(mci);

        MimeMessage message = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithSubMessage(
                MimeMessageBuilder.mimeMessageBuilder()
                    .setMultipartWithBodyParts(
                        MimeMessageBuilder.bodyPartBuilder()
                            .filename("removeMe.tmp")))
            .build();
        Mail mail = mock(Mail.class);
        //When
        boolean actual = mailet.processMultipartPartMessage(message, mail);
        //Then
        assertThat(actual).isTrue();
    }

    @Test
    void processMultipartPartMessageShouldReturnFalseWhenNoPartHasBeenRemovedInSubMultipart() throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "matched")
                .setProperty("pattern", ".*\\.tmp")
                .build();
        mailet.init(mci);

        MimeMessage message = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithSubMessage(
                MimeMessageBuilder.mimeMessageBuilder()
                    .setMultipartWithBodyParts(
                        MimeMessageBuilder.bodyPartBuilder()
                            .filename("dontRemoveMe.other")))
            .build();
        Mail mail = mock(Mail.class);
        //When
        boolean actual = mailet.processMultipartPartMessage(message, mail);
        //Then
        assertThat(actual).isFalse();
    }

    @Test
    void processMultipartPartMessageShouldRemovePartWhenOnePartShouldHaveBeenRemoved() throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "all")
                .setProperty("pattern", ".*")
                .build();
        mailet.init(mci);

        MimeMessage mimeMessage = MimeMessageBuilder.mimeMessageBuilder()
            .setContent(MimeMessageBuilder.multipartBuilder()
                .addBody(MimeMessageBuilder.bodyPartBuilder()
                    .filename("removeMe.tmp")))
            .build();

        Mail mail = mock(Mail.class);
        //When
        mailet.processMultipartPartMessage(mimeMessage, mail);
        //Then
        assertThat(mimeMessage.isMimeType("text/plain")).isTrue();
        assertThat(mimeMessage.getContent()).isEqualTo("");
    }

    @Test
    void processMultipartPartMessageShouldSetFilenameToMatchingAttachmentsWhenAttachmentWithoutFilename(TemporaryFolder temporaryFolder) throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("remove", "matched")
                .setProperty("directory", temporaryFolder.getFolderPath())
                .setProperty("pattern", ".*")
                .build();
        mailet.init(mci);

        MimeMessage mimeMessage = MimeMessageBuilder.mimeMessageBuilder()
            .setMultipartWithBodyParts(
                MimeMessageBuilder.bodyPartBuilder()
                    .build())
            .build();

        Mail mail = FakeMail.builder().name("mail").build();
        //When
        boolean actual = mailet.processMultipartPartMessage(mimeMessage, mail);
        //Then
        assertThat(actual).isTrue();
        Optional<Collection<AttributeValue<String>>> removedAttachments = AttributeUtils.getValueAndCastFromMail(mail, StripAttachment.SAVED_ATTACHMENTS, COLLECTION_STRING_CLASS);
        assertThat(removedAttachments)
            .isPresent()
            .hasValueSatisfying(attachments ->
                    assertThat(attachments).hasSize(1));
    }

    @Test
    void saveAttachmentShouldUsePartNameIfNoFilename(TemporaryFolder temporaryFolder) throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("directory", temporaryFolder.getFolderPath())
                .setProperty("pattern", ".*\\.tmp")
                .build();
        mailet.init(mci);

        Part part = MimeMessageBuilder.bodyPartBuilder()
            .filename("example.tmp")
            .build();
        //When
        Optional<String> maybeFilename = mailet.saveAttachmentToFile(part, ABSENT_MIME_TYPE);
        //Then
        assertThat(maybeFilename).isPresent();
        String filename = maybeFilename.get();
        assertThat(filename).startsWith("example");
        assertThat(filename).endsWith(".tmp");
    }
    
    @Test
    void saveAttachmentShouldReturnAbsentWhenNoFilenameAtAll(TemporaryFolder temporaryFolder) throws Exception {
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("directory", temporaryFolder.getFolderPath())
                .setProperty("pattern", ".*\\.tmp")
                .build();
        mailet.init(mci);
        Part part = MimeMessageBuilder.bodyPartBuilder().build();

        Optional<String> maybeFilename = mailet.saveAttachmentToFile(part, ABSENT_MIME_TYPE);
        assertThat(maybeFilename).isEmpty();
    }
    
    @Test
    void saveAttachmentShouldAddBinExtensionWhenNoFileNameExtension(TemporaryFolder temporaryFolder) throws Exception {
        //Given
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("directory", temporaryFolder.getFolderPath())
                .setProperty("pattern", ".*")
                .build();
        mailet.init(mci);
        Part part = MimeMessageBuilder.bodyPartBuilder().build();
        String fileName = "exampleWithoutSuffix";
        //When
        Optional<String> maybeFilename = mailet.saveAttachmentToFile(part, Optional.of(fileName));
        //Then
        assertThat(maybeFilename).isPresent();
        String filename = maybeFilename.get();
        assertThat(filename).startsWith("exampleWithoutSuffix");
        assertThat(filename).endsWith(".bin");
    }
    
    private Mailet initMailet(TemporaryFolder temporaryFolder) throws Exception {
        Mailet mailet = new StripAttachment();

        FakeMailetConfig mci = FakeMailetConfig.builder()
                .mailetName("Test")
                .setProperty("directory", temporaryFolder.getFolderPath())
                .setProperty("remove", "all")
                .setProperty("pattern", ".*\\.tmp")
                .setProperty("decodeFilename", "true")
                .setProperty("replaceFilenamePattern",
                        "/[ÀÁÂÃÄÅ]/A//,"
                            + "/[Æ]/AE//,"
                            + "/[ÈÉÊË]/E//,"
                            + "/[ÌÍÎÏ]/I//,"
                            + "/[ÒÓÔÕÖ]/O//,"
                            + "/[×]/x//,"
                            + "/[ÙÚÛÜ]/U//,"
                            + "/[àáâãäå]/a//,"
                            + "/[æ]/ae//,"
                            + "/[èéêë]/e/r/,"
                            + "/[ìíîï]/i//,"
                            + "/[òóôõö]/o//,"
                            + "/[ùúûü]/u//,"
                            + "/[^A-Za-z0-9._-]+/_/r/")
                .build();

        mailet.init(mci);
        return mailet;
    }

    @Test
    void fileNameMatchesShouldThrowWhenPatternIsNull() throws Exception {
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("pattern", ".*pattern.*")
                .build();
        mailet.init(mci);

        assertThatThrownBy(() -> mailet.fileNameMatches(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void fileNameMatchesShouldReturnFalseWhenPatternDoesntMatch() throws Exception {
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("pattern", ".*pattern.*")
                .build();
        mailet.init(mci);
        
        assertThat(mailet.fileNameMatches("not matching")).isFalse();
    }

    @Test
    void fileNameMatchesShouldReturnTrueWhenPatternMatches() throws Exception {
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("pattern", ".*pattern.*")
                .build();
        mailet.init(mci);
        
        assertThat(mailet.fileNameMatches("I've got a pattern.")).isTrue();
    }

    @Test
    void fileNameMatchesShouldReturnFalseWhenNotPatternMatches() throws Exception {
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("notpattern", ".*pattern.*")
                .build();
        mailet.init(mci);
        
        assertThat(mailet.fileNameMatches("I've got a pattern.")).isFalse();
    }

    @Test
    void fileNameMatchesShouldReturnTrueWhenNotPatternDoesntMatch() throws Exception {
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("notpattern", ".*pattern.*")
                .build();
        mailet.init(mci);
        
        assertThat(mailet.fileNameMatches("not matching")).isTrue();
    }

    @Test
    void fileNameMatchesShouldReturnFalseWhenPatternAndNotPatternAreTheSame() throws Exception {
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("pattern", ".*pattern.*")
                .setProperty("notpattern", ".*pattern.*")
                .build();
        mailet.init(mci);
        
        assertThat(mailet.fileNameMatches("not matching")).isFalse();
        assertThat(mailet.fileNameMatches("I've got a pattern.")).isFalse();
    }

    @Test
    void fileNameMatchesShouldReturnTrueWhenPatternMatchesAndNotPatternDoesntMatch() throws Exception {
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("pattern", ".*pattern.*")
                .setProperty("notpattern", ".*notpattern.*")
                .build();
        mailet.init(mci);
        
        assertThat(mailet.fileNameMatches("I've got a pattern.")).isTrue();
    }

    @Test
    void fileNameMatchesShouldReturnTrueWhenPatternDoesntMatchesAndNotPatternDoesntMatch() throws Exception {
        StripAttachment mailet = new StripAttachment();
        FakeMailetConfig mci = FakeMailetConfig.builder()
                .setProperty("pattern", ".*pattern.*")
                .setProperty("notpattern", ".*notpattern.*")
                .build();
        mailet.init(mci);
        
        assertThat(mailet.fileNameMatches("o.")).isTrue();
    }

    @Test
    void prependedPrefixShouldAddUnderscoreWhenPrefixIsLessThanThreeCharacters() {
        String prefix = OutputFileName.prependedPrefix("a");
        assertThat(prefix).isEqualTo("__a");
    }

    @Test
    void prependedPrefixShouldReturnPrefixWhenPrefixIsGreaterThanThreeCharacters() {
        String expectedPrefix = "abcd";
        String prefix = OutputFileName.prependedPrefix(expectedPrefix);
        assertThat(prefix).isEqualTo(expectedPrefix);
    }

    @Test
    void getFilenameShouldReturnRandomFilenameWhenExceptionOccurred() throws Exception {
        BodyPart bodyPart = mock(BodyPart.class);
        when(bodyPart.getFileName())
            .thenThrow(new MessagingException());

        StripAttachment mailet = new StripAttachment();
        String filename = mailet.getFilename(bodyPart);

        assertThat(filename).isNotNull();
    }

    @Test
    void getFilenameShouldUseTheContentTypeNameParameterWhenNoContentDispositionFilename() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("pattern", ".*\\.exe")
            .build());
        MimeBodyPart part = new MimeBodyPart();
        part.setText("content");
        part.setHeader("Content-Type", "application/octet-stream; name=\"virus.exe\"");

        assertThat(mailet.getFilename(part)).isEqualTo("virus.exe");
    }

    @Test
    void getFilenameShouldUseTheContentTypeNameParameterWhenContentDispositionHasNoFilename() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("pattern", ".*\\.exe")
            .build());
        MimeBodyPart part = new MimeBodyPart();
        part.setText("content");
        part.setHeader("Content-Type", "application/octet-stream; name=\"virus.exe\"");
        part.setHeader("Content-Disposition", "attachment");

        assertThat(mailet.getFilename(part)).isEqualTo("virus.exe");
    }

    @Test
    void getFilenameShouldNotReturnTheHeaderNameWhenThereIsNoName() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("pattern", ".*\\.exe")
            .build());
        MimeBodyPart part = new MimeBodyPart();
        part.setText("content");
        part.setHeader("Content-Type", "text/calendar; method=REQUEST");

        assertThat(mailet.getFilename(part)).isNotEqualTo("Content-Type");
    }

    @Test
    void getFilenameShouldReadAContentDispositionWithAWhitespaceOnlyFold() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("pattern", ".*\\.exe")
            .build());
        // RFC 5322 4.2: obs-FWS allows a folded line that holds only whitespace
        MimeBodyPart part = new MimeBodyPart(new ByteArrayInputStream(String.join("\r\n",
                "Content-Type: application/octet-stream",
                "Content-Disposition: attachment;",
                " ",
                " filename=\"virus.exe\"",
                "",
                "content",
                "")
            .getBytes(StandardCharsets.US_ASCII)));

        assertThat(mailet.getFilename(part)).isEqualTo("virus.exe");
    }

    @Test
    void getFilenameShouldReadAContentTypeWithAWhitespaceOnlyFold() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("pattern", ".*\\.exe")
            .build());
        MimeBodyPart part = new MimeBodyPart(new ByteArrayInputStream(String.join("\r\n",
                "Content-Type: application/octet-stream;",
                " ",
                " name=\"virus.exe\"",
                "",
                "content",
                "")
            .getBytes(StandardCharsets.US_ASCII)));

        assertThat(mailet.getFilename(part)).isEqualTo("virus.exe");
    }

    private static final String SINGLE_PART_EXE = String.join("\r\n",
        "Message-ID: <single@domain.tld>",
        "Subject: hello",
        "MIME-Version: 1.0",
        "Content-Type: application/octet-stream; name=\"x.exe\"",
        "Content-Disposition: attachment; filename=\"x.exe\"",
        "",
        "payload",
        "");

    private static Mail strip(String remove, String pattern, String message) throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", remove)
            .setProperty("pattern", pattern)
            .build());
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(message));
        mailet.service(mail);
        return mail;
    }

    private static List<String> removed(Mail mail) {
        return AttributeUtils.getValueAndCastFromMail(mail, StripAttachment.REMOVED_ATTACHMENTS, COLLECTION_STRING_CLASS)
            .orElse(List.of())
            .stream()
            .map(AttributeValue::value)
            .toList();
    }

    @ParameterizedTest
    @CsvSource({"all,.*", "matched,.*\\.exe"})
    void serviceShouldEmptyASinglePartMessageThatIsAnAttachment(String remove, String pattern) throws Exception {
        Mail mail = strip(remove, pattern, SINGLE_PART_EXE);

        assertThat(MimeMessageUtil.asString(mail.getMessage()))
            .contains("Subject: hello")
            .contains("Content-Type: text/plain")
            .doesNotContain("payload")
            .doesNotContain("x.exe");
        assertThat(removed(mail)).containsExactly("x.exe");
    }

    @ParameterizedTest
    @CsvSource({"no,.*", "matched,.*\\.pdf"})
    void serviceShouldKeepASinglePartMessageThatIsNotToBeRemoved(String remove, String pattern) throws Exception {
        assertThat(MimeMessageUtil.asString(strip(remove, pattern, SINGLE_PART_EXE).getMessage()))
            .isEqualTo(SINGLE_PART_EXE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"all", "matched"})
    void serviceShouldKeepTheTextOfAMessageWithoutAttachment(String remove) throws Exception {
        String message = "Subject: hello\r\nContent-Type: text/plain\r\n\r\ntext\r\n";

        // The random name given to unnamed parts matches
        assertThat(MimeMessageUtil.asString(strip(remove, ".*", message).getMessage())).isEqualTo(message);
    }

    @ParameterizedTest
    @CsvSource({"a.pdf,a.exe", "a.exe,a.pdf"})
    void serviceShouldMatchBothFileNamesOfAPart(String fileName, String name) throws Exception {
        Mail mail = strip("matched", ".*\\.exe", String.join("\r\n",
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: text/plain",
            "",
            "text",
            "--b",
            "Content-Type: application/octet-stream; name=\"" + name + "\"",
            "Content-Disposition: attachment; filename=\"" + fileName + "\"",
            "",
            "payload",
            "--b--",
            ""));

        assertThat(MimeMessageUtil.asString(mail.getMessage()))
            .contains("text")
            .doesNotContain("payload");
        assertThat(removed(mail)).containsExactly("a.exe");
    }

    private static String forwarding(String attachedMessage) {
        return String.join("\r\n",
            "Content-Type: multipart/mixed; boundary=outer",
            "",
            "--outer",
            "Content-Type: text/plain",
            "",
            "see attached",
            "--outer",
            "Content-Type: message/rfc822",
            "",
            attachedMessage,
            "--outer--",
            "");
    }

    @Test
    void serviceShouldRemoveTheMatchingAttachmentsOfAnAttachedMessage() throws Exception {
        Mail mail = strip("matched", ".*\\.exe", forwarding(String.join("\r\n",
            "Message-ID: <attached@domain.tld>",
            "Subject: forwarded",
            "Content-Type: multipart/mixed; boundary=inner",
            "",
            "--inner",
            "Content-Type: text/plain",
            "",
            "forwarded text",
            "--inner",
            "Content-Type: application/octet-stream; name=\"x.exe\"",
            "",
            "payload",
            "--inner--",
            "")));

        assertThat(MimeMessageUtil.asString(mail.getMessage()))
            .contains("see attached")
            .contains("Message-ID: <attached@domain.tld>")
            .contains("Subject: forwarded")
            .contains("forwarded text")
            .doesNotContain("payload");
        assertThat(removed(mail)).containsExactly("x.exe");
    }

    @Test
    void serviceShouldEmptyAMatchingSinglePartAttachedMessage() throws Exception {
        Mail mail = strip("matched", ".*\\.exe", forwarding(SINGLE_PART_EXE));

        assertThat(MimeMessageUtil.asString(mail.getMessage()))
            .contains("see attached")
            .contains("Message-ID: <single@domain.tld>")
            .contains("Subject: hello")
            .doesNotContain("payload");
    }

    @Test
    void serviceShouldNotChangeAnAttachedMessageWithoutMatchingAttachment() throws Exception {
        String message = forwarding(SINGLE_PART_EXE);

        assertThat(MimeMessageUtil.asString(strip("matched", ".*\\.pdf", message).getMessage())).isEqualTo(message);
    }

    @Test
    void serviceShouldNotCollectThePartsOfAttachedMessagesWhenNoRemovalIsConfigured() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("mimeType", "text/calendar")
            .setProperty("attribute", "rawIcalendar")
            .build());
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(forwarding("Content-Type: text/calendar\r\n\r\nBEGIN:VCALENDAR\r\n")));

        mailet.service(mail);

        // The invitation of a forwarded message is not addressed to the recipient
        assertThat(mail.getAttribute(AttributeName.of("rawIcalendar"))).isEmpty();
    }

    @Test
    void serviceShouldFailWhenRemovalIsConfiguredAndAttachedMessagesAreDeeplyNested() {
        String message = "Content-Type: message/rfc822\r\n\r\n".repeat(1_000) + SINGLE_PART_EXE;

        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertThatThrownBy(() -> strip("matched", ".*\\.exe", message)).isInstanceOf(MailetException.class));
    }

    @Test
    void anUndecodableFileNameShouldNotHideTheOtherOne() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("pattern", ".*\\.exe")
            .setProperty("decodeFilename", "true")
            .build());
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(String.join("\r\n",
            "Content-Type: application/octet-stream; name=\"=?x-bogus?Q?a?=\"",
            "Content-Disposition: attachment; filename=\"x.exe\"",
            "",
            "payload",
            "")));

        mailet.service(mail);

        assertThat(removed(mail)).containsExactly("x.exe");
    }

    @ParameterizedTest
    @ValueSource(strings = {"inline; foo", "", "\"attachment\""})
    void serviceShouldKeepATextMessageWithAMalformedContentDisposition(String disposition) throws Exception {
        String message = "Content-Type: text/plain\r\nContent-Disposition: " + disposition + "\r\n\r\ntext\r\n";

        assertThat(MimeMessageUtil.asString(strip("matched", ".*\\.exe", message).getMessage())).isEqualTo(message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "text/plain charset=utf-8", "text/html"})
    void removingAllAttachmentsShouldKeepTheTextOfAMessage(String contentType) throws Exception {
        String message = "Content-Type: " + contentType + "\r\n\r\ntext\r\n";

        assertThat(MimeMessageUtil.asString(strip("all", ".*", message).getMessage())).isEqualTo(message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Content-Type: text/plain; name=\"body.txt\"", "Content-Type: text/html\r\nContent-Disposition: inline; filename=\"body.html\""})
    void removingAllAttachmentsShouldKeepANamedTextThatIsNotAnAttachment(String fields) throws Exception {
        String message = fields + "\r\n\r\ntext\r\n";

        assertThat(MimeMessageUtil.asString(strip("all", ".*", message).getMessage())).isEqualTo(message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\r\n"})
    void serviceShouldKeepAnAttachedMessageMadeOfItsHeaderOnly(String end) throws Exception {
        String message = forwarding("Subject: original\r\nContent-Type: multipart/mixed; boundary=inner\r\n" + end);

        assertThat(MimeMessageUtil.asString(strip("matched", ".*\\.exe", message).getMessage())).isEqualTo(message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "The body was removed\r\n",
        "--inner\r\nContent-Type: text/plain\r\n\r\ntext\r\n--inner\r\nContent-Type: multipart/alternative; boundary=cut\r\n\r\n",
        "--inner\r\nContent-Type: multipart/alternative; boundary=cut\r\n\r\nThe body was removed\r\n--inner--\r\n"})
    void serviceShouldKeepAnAttachedMessageHoldingAMultipartWithoutBoundary(String body) throws Exception {
        String message = forwarding("Subject: original\r\nContent-Type: multipart/mixed; boundary=inner\r\n\r\n" + body);

        assertThat(MimeMessageUtil.asString(strip("matched", ".*\\.exe", message).getMessage())).isEqualTo(message);
    }

    @Test
    void serviceShouldFailWhenRemovalIsConfiguredAndTheContentTypeOfAnAttachedMessageIsMalformed() {
        assertThatThrownBy(() -> strip("matched", ".*\\.exe", forwarding(MALFORMED_TOP_CONTENT_TYPE_MESSAGE)))
            .isInstanceOf(MailetException.class);
    }

    @Test
    void serviceShouldRemoveTheMatchingAttachmentsOfACutAttachedMessage() throws Exception {
        String message = forwarding(String.join("\r\n",
            "Subject: original",
            "Content-Type: multipart/mixed; boundary=inner",
            "",
            "--inner",
            "Content-Type: text/plain",
            "",
            "kept text",
            "--inner",
            "Content-Type: application/octet-stream",
            "Content-Disposition: attachment; filename=\"a.exe\"",
            "",
            "removed content",
            "--inner",
            "Content-Type: multipart/alternative; boundary=cut",
            "",
            ""));

        assertThat(MimeMessageUtil.asString(strip("matched", ".*\\.exe", message).getMessage()))
            .contains("Subject: original", "kept text")
            .doesNotContain("a.exe", "removed content");
    }

    @ParameterizedTest
    @ValueSource(strings = {"no", "matched", "all"})
    void serviceShouldNotLeaveAFileNorRemoveAnAttachmentThatCannotBeDecoded(String remove, TemporaryFolder temporaryFolder) throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", remove)
            .setProperty("pattern", ".*\\.ics")
            .setProperty("directory", temporaryFolder.getFolderPath())
            .build());
        String message = String.join("\r\n",
            "Content-Type: multipart/mixed; boundary=b",
            "",
            "--b",
            "Content-Type: text/calendar",
            "Content-Disposition: attachment; filename=\"invite.ics\"",
            "Content-Transfer-Encoding: x-unknown",
            "",
            "BEGIN:VCALENDAR",
            "--b--",
            "");
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(message));

        if (remove.equals("no")) {
            mailet.service(mail);
        } else {
            assertThatThrownBy(() -> mailet.service(mail)).isInstanceOf(MailetException.class);
        }

        assertThat(new File(temporaryFolder.getFolderPath()).list()).isEmpty();
        assertThat(MimeMessageUtil.asString(mail.getMessage())).isEqualTo(message);
    }

    @Test
    void removingAMimeTypeShouldKeepTheTextOfAMessage() throws Exception {
        StripAttachment mailet = new StripAttachment();
        mailet.init(FakeMailetConfig.builder()
            .mailetName("Test")
            .setProperty("remove", "matched")
            .setProperty("mimeType", "text/html")
            .build());
        String message = "Content-Type: text/html\r\n\r\n<p>text</p>\r\n";
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(message));

        mailet.service(mail);

        assertThat(MimeMessageUtil.asString(mail.getMessage())).isEqualTo(message);
    }
}
