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

package org.apache.james.mailbox.store.mail.model.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.apache.james.mailbox.model.Cid;
import org.apache.james.mailbox.model.ContentType;
import org.apache.james.mailbox.model.ParsedAttachment;
import org.apache.james.mdn.MDN;
import org.apache.james.mdn.MDNReport;
import org.apache.james.mdn.action.mode.DispositionActionMode;
import org.apache.james.mdn.fields.Disposition;
import org.apache.james.mdn.fields.ReportingUserAgent;
import org.apache.james.mdn.sending.mode.DispositionSendingMode;
import org.apache.james.mdn.type.DispositionType;
import org.apache.james.mime4j.codec.DecodeMonitor;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.message.DefaultMessageBuilder;
import org.apache.james.mime4j.message.DefaultMessageWriter;
import org.apache.james.mime4j.stream.MimeConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;
import com.google.common.hash.Hashing;

class MessageParserImplTest {
    MessageParserImpl testee;

    @BeforeEach
    void setup() {
        testee = new MessageParserImpl();
    }

    @Test
    void getAttachmentsShouldBeEmptyWhenNoAttachment() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/noAttachment.eml"));

        assertThat(attachments.getAttachments()).isEmpty();
    }

    @Test
    void getAttachmentsShouldIgnoreInlineWhenMixedMultipart() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/inlined-mixed.eml"));

        assertThat(attachments.getAttachments()).hasSize(2);
    }

    @Test
    void getAttachmentsShouldRetrieveAttachmentsWhenOneAttachment() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneAttachmentAndSomeTextInlined.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachmentsShouldRetrieveAttachmentNameWhenOne() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneAttachmentAndSomeTextInlined.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
        Optional<String> expectedName = Optional.of("exploits_of_a_mom.png");
        assertThat(attachments.getAttachments().get(0).getName()).isEqualTo(expectedName);
    }

    @Test
    void getAttachmentsShouldRetrieveAttachmentNameWhenOneContainingNonASCIICharacters() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/messageWithNonASCIIFilenameAttachment.eml"));
        assertThat(attachments.getAttachments()).hasSize(1);
        assertThat(attachments.getAttachments().get(0).getName()).contains("ديناصور.odt");
    }

    @Test
    void getAttachmentsShouldRetrieveEmptyNameWhenNone() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneAttachmentWithoutName.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
        assertThat(attachments.getAttachments().get(0).getName()).isEqualTo(Optional.empty());
    }

    @Test
    void getAttachmentsShouldNotFailWhenContentTypeIsNotHere() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneAttachmentWithoutContentType.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
        assertThat(attachments.getAttachments().get(0).getContentType())
            .isEqualTo(ContentType.of("application/octet-stream"));
    }

    @Test
    void getAttachmentsShouldNotFailWhenContentTypeIsEmpty() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneAttachmentWithEmptyContentType.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
        assertThat(attachments.getAttachments().get(0).getContentType())
            .isEqualTo(ContentType.of("application/octet-stream"));
    }

    @Test
    void getAttachmentsShouldRetrieveTheAttachmentContentTypeWhenOneAttachment() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneAttachmentAndSomeTextInlined.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
        assertThat(attachments.getAttachments().get(0).getContentType())
            .isEqualTo(ContentType.of("application/octet-stream;\tname=\"exploits_of_a_mom.png\""));
    }

    @Test
    void retrieveAttachmentsShouldNotFailOnMessagesWithManyHeaders() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/mailWithManyHeaders.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void retrieveAttachmentsShouldNotFailOnMessagesWithLongHeaders() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/mailWithLongHeaders.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachmentsShouldRetrieveTheAttachmentContentTypeWhenOneAttachmentWithSimpleContentType() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneAttachmentWithSimpleContentType.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
        assertThat(attachments.getAttachments().get(0).getContentType())
            .isEqualTo(ContentType.of("application/octet-stream"));
    }

    @Test
    void getAttachmentsShouldReturnTheExpectedAttachment() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneAttachmentAndSomeTextInlined.eml"));

        ParsedAttachment attachment = attachments.getAttachments().get(0);
        assertThat(attachment.getContent().openStream())
            .hasSameContentAs(ClassLoader.getSystemResourceAsStream("eml/gimp.png"));
    }

    @Test
    void getAttachmentsShouldRetrieveAttachmentsWhenTwo() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/twoAttachments.eml"));

        assertThat(attachments.getAttachments()).hasSize(2);
    }

    @Test
    void retrieveAttachmentShouldUseFilenameAsNameWhenNoName() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/filenameOnly.eml"));

        assertThat(attachments.getAttachments()).hasSize(1)
            .extracting(ParsedAttachment::getName)
            .allMatch(Optional::isPresent)
            .extracting(Optional::get)
            .containsExactly("inventory.csv");
    }

    @Test
    void retrieveAttachmentShouldUseNameWhenBothNameAndFilename() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/filenameAndName.eml"));

        assertThat(attachments.getAttachments()).hasSize(1)
            .extracting(ParsedAttachment::getName)
            .allMatch(Optional::isPresent)
            .extracting(Optional::get)
            .containsExactly("good.csv");
    }

    @Test
    void getAttachmentsShouldRetrieveEmbeddedAttachmentsWhenSome() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/embeddedAttachmentWithInline.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachmentsShouldRetrieveInlineAttachmentsWhenSome() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/embeddedAttachmentWithAttachment.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachmentsShouldRetrieveTheAttachmentCIDWhenOne() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneInlinedAttachment.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
        assertThat(attachments.getAttachments().get(0).getCid()).isEqualTo(Optional.of(Cid.from("part1.37A15C92.A7C3488D@linagora.com")));
    }

    @Test
    void getAttachmentsShouldSetInlineWhenOneInlinedAttachment() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneInlinedAttachment.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
        assertThat(attachments.getAttachments().get(0).isInline()).isTrue();
    }

    @Test
    void getAttachementsShouldRetrieveHtmlAttachementsWhenSome() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneHtmlAttachmentAndSomeTextInlined.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachementsShouldRetrieveAttachmentsWhenSomeAreInTheMultipartAlternative() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/invitationEmailFromOP.eml"));
        
        assertThat(attachments.getAttachments()).hasSize(6);
    }

    @Test
    void getAttachmentsShouldNotConsiderUnknownContentDispositionAsAttachments() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/unknownDisposition.eml"));

        assertThat(attachments.getAttachments()).hasSize(0);
    }

    @Test
    void getAttachmentsShouldConsiderNoContentDispositionAsAttachmentsWhenCID() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/noContentDispositionWithCID.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachmentsShouldRetrieveAttachmentsWhenNoCidForInlined() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneInlinedAttachmentWithNoCid.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachmentsShouldRetrieveAttachmentsWhenEmptyCidForInlined() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneInlinedAttachmentWithEmptyCid.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachmentsShouldRetrieveAttachmentsWhenBlankCidForInlined() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/oneInlinedAttachmentWithBlankCid.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachmentsShouldRetrieveAttachmentsWhenOneFailOnWrongContentDisposition() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/multiAttachmentsWithOneWrongContentDisposition.eml"));

        assertThat(attachments.getAttachments()).hasSize(2);
    }

    @Test
    void getAttachmentsShouldRetrieveOneAttachmentWhenMessageWithAttachmentContentDisposition() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(
            ClassLoader.getSystemResourceAsStream("eml/emailWithOnlyAttachment.eml"));

        assertThat(attachments.getAttachments()).hasSize(1);
    }

    @Test
    void getAttachmentsShouldRetrieveCharset() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(
            ClassLoader.getSystemResourceAsStream("eml/charset.eml"));

        assertThat(attachments.getAttachments()).hasSize(1)
            .first()
            .satisfies(attachment -> assertThat(attachment.getContentType())
                .isEqualTo(ContentType.of("text/calendar; charset=\"iso-8859-1\"; method=COUNTER")));
    }

    @Test
    void getAttachmentsShouldRetrieveAllPartsCharset() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(
            ClassLoader.getSystemResourceAsStream("eml/charset2.eml"));

        assertThat(attachments.getAttachments()).hasSize(2)
            .extracting(ParsedAttachment::getContentType)
            .containsOnly(ContentType.of("text/calendar; charset=\"iso-8859-1\"; method=COUNTER"),
                ContentType.of("text/calendar; charset=\"iso-4444-5\"; method=COUNTER"));
    }

    @Test
    void getAttachmentsShouldNotConsiderTextCalendarAsAttachmentsByDefault() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(
            ClassLoader.getSystemResourceAsStream("eml/calendar.eml"));

        assertThat(attachments.getAttachments())
            .isEmpty();
    }

    @Test
    void getAttachmentsShouldConsiderTextCalendarAsAttachments() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(
            ClassLoader.getSystemResourceAsStream("eml/calendar2.eml"));

        assertThat(attachments.getAttachments())
            .hasSize(1)
            .extracting(ParsedAttachment::getContentType)
            .containsExactly(ContentType.of("text/calendar; charset=\"utf-8\"; method=COUNTER"));
    }

    @Test
    void gpgSignatureShouldBeConsideredAsAnAttachment() throws Exception {
        MessageParser.ParsingResult attachments = testee.retrieveAttachments(
            ClassLoader.getSystemResourceAsStream("eml/signedMessage.eml"));

        assertThat(attachments.getAttachments()).hasSize(2)
            .extracting(ParsedAttachment::getName)
            .allMatch(Optional::isPresent)
            .extracting(Optional::get)
            .containsOnly("message suivi", "signature.asc");
    }

    @Test
    void mdnReportShouldNotBeConsideredAsAttachmentWhenDispositionContentType() throws Exception {
        Message message = MDN.builder()
            .humanReadableText("A little test")
            .report(MDNReport.builder()
                .dispositionField(Disposition.builder()
                    .actionMode(DispositionActionMode.Automatic)
                    .sendingMode(DispositionSendingMode.Automatic)
                    .type(DispositionType.Processed)
                    .build())
                .originalMessageIdField("zeugzev@domain.tld")
                .reportingUserAgentField(ReportingUserAgent.builder().userAgentName("Thunderbird").build())
                .finalRecipientField("user@domain.tld")
                .originalRecipientField("user@domain.tld")
                .build())
            .build()
            .asMime4JMessageBuilder()
            .build();

        List<ParsedAttachment> result = testee.retrieveAttachments(new ByteArrayInputStream(DefaultMessageWriter.asBytes(message)))
            .getAttachments();
        assertThat(result).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Content-Disposition: attachment; filename=\"a\0b\"\r\n\r\nbody\r\n",
        "Content-Disposition: attachment; filename=\"=?utf-8?B?YQBi?=\"\r\n\r\nbody\r\n",
        "Content-Disposition: attachment; filename=\"=?utf-8?B?YQ0KYg==?=\"\r\n\r\nbody\r\n"})
    void retrieveAttachmentsShouldNotKeepControlCharactersInName(String message) throws Exception {
        MessageParser.ParsingResult result = testee.retrieveAttachments(
            new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.getAttachments()).hasSize(1);
        assertThat(result.getAttachments().get(0).getName())
            .hasValueSatisfying(name -> assertThat(name).doesNotContainPattern("[\\x00-\\x1F\\x7F]"));
    }

    @Test
    void retrieveAttachmentsShouldReplaceControlCharactersBySpaces() throws Exception {
        String message = "Content-Disposition: attachment; filename=\"=?utf-8?B?YQBi?=\"\r\n\r\nbody\r\n";
        MessageParser.ParsingResult result = testee.retrieveAttachments(
            new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.getAttachments().get(0).getName()).contains("a b");
    }

    static Stream<String> emlResources() throws Exception {
        try (Stream<Path> files = Files.list(Paths.get(ClassLoader.getSystemResource("eml").toURI()))) {
            return files.map(path -> path.getFileName().toString())
                .filter(name -> name.endsWith(".eml"))
                .sorted()
                .toList()
                .stream();
        }
    }

    @ParameterizedTest
    @MethodSource("emlResources")
    void retrieveAttachmentsShouldNotChangeWhenSkippingTheTextBodies(String eml) throws Exception {
        // Reference: the whole message decoded, as before text bodies were skipped
        DefaultMessageBuilder builder = new DefaultMessageBuilder();
        builder.setMimeEntityConfig(MimeConfig.PERMISSIVE);
        builder.setDecodeMonitor(DecodeMonitor.SILENT);
        Message fullyDecoded = builder.parseMessage(ClassLoader.getSystemResourceAsStream("eml/" + eml));

        MessageParser.ParsingResult result = testee.retrieveAttachments(ClassLoader.getSystemResourceAsStream("eml/" + eml));

        assertThat(describe(result.getAttachments()))
            .isEqualTo(describe(testee.retrieveAttachments(fullyDecoded)));
    }

    private List<String> describe(List<ParsedAttachment> attachments) throws Exception {
        ImmutableList.Builder<String> descriptions = ImmutableList.builder();
        for (ParsedAttachment attachment : attachments) {
            descriptions.add(attachment.getContentType().asString() + " " + attachment.getName() + " " + attachment.getCid()
                + " " + attachment.isInline() + " " + Hashing.sha256().hashBytes(attachment.getContent().read()));
        }
        return descriptions.build();
    }

    @Test
    void retrieveAttachmentsShouldKeepATextAttachmentPlacedBeforeTheBody() throws Exception {
        String message = "Content-Type: multipart/mixed; boundary=\"b\"\r\n" +
            "\r\n" +
            "--b\r\n" +
            "Content-Type: text/csv\r\n" +
            "Content-Disposition: attachment; filename=\"data.csv\"\r\n" +
            "Content-Transfer-Encoding: base64\r\n" +
            "\r\n" +
            Base64.getMimeEncoder().encodeToString("a,b\r\n1,2\r\n".getBytes(StandardCharsets.UTF_8)) + "\r\n" +
            "--b\r\n" +
            "Content-Type: text/plain; charset=UTF-8\r\n" +
            "Content-Transfer-Encoding: quoted-printable\r\n" +
            "\r\n" +
            "the body=3D\r\n" +
            "--b--\r\n";

        List<ParsedAttachment> attachments = testee.retrieveAttachments(new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8)))
            .getAttachments();

        assertThat(attachments).singleElement()
            .satisfies(attachment -> {
                assertThat(attachment.getName()).contains("data.csv");
                assertThat(attachment.getContent().asCharSource(StandardCharsets.UTF_8).read()).isEqualTo("a,b\r\n1,2\r\n");
            });
    }

    private List<ParsedAttachment> attachmentsOfAlternativeWithHtmlPart(String htmlPartHeaders) throws Exception {
        String message = "Content-Type: multipart/alternative; boundary=\"b\"\r\n" +
            "\r\n" +
            "--b\r\n" +
            htmlPartHeaders +
            "\r\n" +
            "<p>the body</p>\r\n" +
            "--b--\r\n";
        return testee.retrieveAttachments(new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8)))
            .getAttachments();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Content-Type: text/html; charset=UTF-8\r\n",
        "Content-Type: text/html; charset=UTF-8\r\nContent-Disposition: inline\r\n",
        "Content-Type: text/html; charset=UTF-8; name=\"page.html\"\r\n"})
    void retrieveAttachmentsShouldNotKeepTheBodyOfAnAlternative(String htmlPartHeaders) throws Exception {
        assertThat(attachmentsOfAlternativeWithHtmlPart(htmlPartHeaders)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Content-Type: text/html; charset=UTF-8\r\nContent-Disposition: attachment\r\n",
        "Content-Type: text/html; charset=UTF-8\r\nContent-Disposition: inline; filename=\"page.html\"\r\n",
        "Content-Type: text/html; charset=UTF-8; name=\"page.html\"\r\nContent-Disposition: inline\r\n",
        "Content-Type: text/html; charset=UTF-8; name*=UTF-8''r%C3%A9sum%C3%A9.html\r\nContent-Disposition: inline\r\n",
        "Content-Type: text/html; charset=UTF-8\r\nContent-Disposition: inline\r\nContent-ID: <part@domain.tld>\r\n",
        "Content-Type: text/vcard; charset=UTF-8\r\nContent-Disposition: inline\r\n"})
    void retrieveAttachmentsShouldKeepAFileInAnAlternative(String htmlPartHeaders) throws Exception {
        assertThat(attachmentsOfAlternativeWithHtmlPart(htmlPartHeaders)).hasSize(1);
    }

    @Test
    void retrieveAttachmentsShouldNotKeepASinglePartInlineTextBody() throws Exception {
        String message = "Content-Type: text/plain; charset=UTF-8\r\n" +
            "Content-Disposition: inline\r\n" +
            "\r\n" +
            "the body\r\n";

        assertThat(testee.retrieveAttachments(new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8))).getAttachments())
            .isEmpty();
    }

    @Test
    void retrieveAttachmentsShouldKeepASinglePartTextAttachment() throws Exception {
        String message = "Content-Type: text/plain; charset=UTF-8\r\n" +
            "Content-Disposition: attachment; filename=\"notes.txt\"\r\n" +
            "\r\n" +
            "the notes\r\n";

        assertThat(testee.retrieveAttachments(new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8))).getAttachments())
            .singleElement()
            .satisfies(attachment -> assertThat(attachment.getName()).contains("notes.txt"));
    }

    @Test
    void retrieveAttachmentsShouldBoundTheNumberOfAttachments() throws Exception {
        String message = "Content-Type: multipart/mixed; boundary=b\r\n\r\n" +
            "--b\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment\r\n\r\nx\r\n".repeat(5) +
            "--b--\r\n";

        assertThat(new MessageParserImpl(3).retrieveAttachments(new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8))).getAttachments())
            .hasSize(3);
    }

    @Test
    void aNegativeNumberOfAttachmentsShouldBeRejected() {
        assertThatThrownBy(() -> new MessageParserImpl(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void noAttachmentShouldBeExtractedFromASinglePartMessageWhenTheLimitIsZero() throws Exception {
        String message = "Content-Type: application/pdf; name=a.pdf\r\nContent-Disposition: attachment; filename=a.pdf\r\n\r\ncontent";

        assertThat(new MessageParserImpl(0).retrieveAttachments(new ByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8))).getAttachments())
            .isEmpty();
    }
}
