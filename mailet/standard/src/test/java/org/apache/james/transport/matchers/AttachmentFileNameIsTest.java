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

package org.apache.james.transport.matchers;

import static org.apache.mailet.base.MailAddressFixture.ANY_AT_JAMES;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import jakarta.mail.internet.MimeMessage;

import org.apache.james.core.MailAddress;
import org.apache.james.core.builder.MimeMessageBuilder;
import org.apache.james.util.MimeMessageUtil;
import org.apache.mailet.Mail;
import org.apache.mailet.base.test.FakeMail;
import org.apache.mailet.base.test.FakeMatcherConfig;
import org.junit.jupiter.api.Test;

import com.google.common.primitives.Bytes;

class AttachmentFileNameIsTest {
    private static byte[] zip(String entryName, byte[] content) throws IOException {
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zip)) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content);
            zos.closeEntry();
        }
        return zip.toByteArray();
    }

    @Test
    void shouldMatchWhenMultipartMixedAndRightFileName() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setMultipartWithBodyParts(
                    MimeMessageBuilder.bodyPartBuilder()
                        .disposition("attachment")
                        .filename("xxx.zip")))
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("xxx.zip")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldNotMatchWhenMultipartMixedAndWrongFileName() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setMultipartWithBodyParts(
                    MimeMessageBuilder.bodyPartBuilder()
                        .disposition("attachment")
                        .filename("xxx.zip")))
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("yyy.zip")
            .build());

        assertThat(testee.match(mail))
            .isNull();
    }

    @Test
    void shouldMatchRecursively() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setContent(MimeMessageBuilder.multipartBuilder()
                    .addBodies(MimeMessageBuilder.bodyPartBuilder()
                        .data(MimeMessageBuilder.multipartBuilder()
                            .addBody(MimeMessageBuilder.bodyPartBuilder()
                                .disposition("attachment")
                                .filename("xxx.zip"))
                            .build()
                        )))
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("xxx.zip")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldLookIntoMultipartAlternative() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setContent(MimeMessageBuilder.multipartBuilder()
                    .subType("alternative")
                    .addBody(MimeMessageBuilder.bodyPartBuilder()
                        .data("text"))
                    .addBody(MimeMessageBuilder.bodyPartBuilder()
                        .data(MimeMessageBuilder.multipartBuilder()
                            .subType("mixed")
                            .addBody(MimeMessageBuilder.bodyPartBuilder()
                                .type("text/html")
                                .data("<p>html</p>"))
                            .addBody(MimeMessageBuilder.bodyPartBuilder()
                                .disposition("attachment")
                                .filename("xxx.zip"))
                            .build())))
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("xxx.zip")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldMatchSingleBody() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain; name=\"file.txt\"")
                .addHeader("Content-Disposition", "attachment")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("file.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldMatchWhenLong() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain")
                .addHeader("Content-Disposition", "attachment;\n" +
                    " filename*0=\"looooooooooooooooooooooooooooooooooooooooooooooooooooooooooo\";\n" +
                    " filename*1=\"oooooooooooooooooooooooooooooooooooooong_fiiiiiiiiiiiiiiiiii\";\n" +
                    " filename*2=\"iiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiileeeeeeeeeeeeeeeeeee\";\n" +
                    " filename*3=\"eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee.txt\""))
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("*.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldSupportWildcardPrefix() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain; name=\"file.txt\"")
                .addHeader("Content-Disposition", "attachment")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("*.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void doNotSupportSuffix() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain; name=\"file.txt\"")
                .addHeader("Content-Disposition", "attachment")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("file*")
            .build());

        assertThat(testee.match(mail))
            .isNull();
    }

    @Test
    void supportComaSeparatedValues() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain; name=\"file.txt\"")
                .addHeader("Content-Disposition", "attachment")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("any.zip,*.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void supportSpaceSeparatedValues() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain; name=\"file.txt\"")
                .addHeader("Content-Disposition", "attachment")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("any.zip,*.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void supportComaSpaceSeparatedValues() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain; name=\"file.txt\"")
                .addHeader("Content-Disposition", "attachment")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("any.zip, *.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldNotMatchInNestedMessages() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setMultipartWithSubMessage(MimeMessageBuilder.mimeMessageBuilder()
                    .setText("abc", "text/plain; name=\"file.txt\"")
                    .addHeader("Content-Disposition", "attachment"))
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("file.txt")
            .build());

        assertThat(testee.match(mail))
            .isNull();
    }

    @Test
    void shouldMatchNestedMessages() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setMultipartWithSubMessage(MimeMessageBuilder.mimeMessageBuilder()
                    .setText("abc", "text/plain; name=\"file.txt\"")
                    .addHeader("Content-Disposition", "attachment"))
                .addHeader("Content-Disposition", "attachment; filename=\"msg.eml\"")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("msg.eml")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldMatchInline() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain; name=\"file.txt\"")
                .addHeader("Content-Disposition", "inline")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("file.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldMatchWhenFileNameIsOnContentDisposition() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain")
                .addHeader("Content-Disposition", "attachment; filename=\"file.txt\"")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("file.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldBeCaseInsensitive() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain")
                .addHeader("Content-Disposition", "attachment; filename=\"FiLe.txt\"")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("fIlE.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldSupportMultilineFilename() throws Exception {
        /*Content-Type: text/plain;
        name*0=fiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiii;
        name*1=iiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiile;
        name*2=.txt; charset=us-ascii
        */
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain;\r\n name=\"fiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiile.txt\"")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("fiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiile.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldSupportMultilineFilenameWithTrailingStar() throws Exception {
        /*Content-Type: text/plain;
        name*0=fiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiii;
        name*1=iiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiile;
        name*2=.txt; charset=us-ascii
        */

        MimeMessage mimeMessage = MimeMessageUtil.mimeMessageFromBytes(("Content-Type: text/plain;\r\n" +
            "        name*0*=fiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiii;\r\n" +
            "        name*1*=iiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiile;\r\n" +
            "        name*2*=.txt; charset=us-ascii\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(mimeMessage)
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("fiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiile.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldSupportMultilineFilename2() throws Exception {
        /*Content-Type: text/plain;
        name*0=fiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiii;
        name*1=iiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiile;
        name*2=.txt; charset=us-ascii
        */

        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain;\r\n name=\"" + "fiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiiile".repeat(7) + ".txt\"")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("*.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldSupportTrimming() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain")
                .addHeader("Content-Disposition", "attachment; filename=\"  file.txt\"")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("file.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldSupportQEncoding() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain")
                .addHeader("Content-Disposition", "attachment; filename=\"=?US-ASCII?Q?IHE=5FXDM.zip?=\"")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("IHE_XDM.zip")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void conditionShouldSupportQEncoding() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setText("abc", "text/plain")
                .addHeader("Content-Disposition", "attachment; filename=\"=?ISO-8859-1?Q?2023_avis_d'=E9ch=E9ance_vakant_facture.pdf?=\"")
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("=?ISO-8859-1?Q?2023_avis_d'=E9ch=E9ance_vakant_facture.pdf?=")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldLookupIntoZipEntryWhenRequested() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setMultipartWithBodyParts(MimeMessageBuilder.bodyPartBuilder()
                    .filename("sonde.zip")
                    .data(zip("sonde.txt", "content".getBytes(StandardCharsets.UTF_8))))
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("-z sonde.txt")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void zipNestingIsNotSupported() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setMultipartWithBodyParts(MimeMessageBuilder.bodyPartBuilder()
                    .filename("sonde.zip")
                    .data(zip("sonde.zip", zip("sonde.txt", "content".getBytes(StandardCharsets.UTF_8)))))
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("-z sonde.txt")
            .build());

        assertThat(testee.match(mail))
            .isNull();
    }

    @Test
    void shouldLookupIntoZipEntryOnlyWhenRequested() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setMultipartWithBodyParts(MimeMessageBuilder.bodyPartBuilder()
                    .filename("sonde.zip")
                    .data(zip("sonde.txt", "content".getBytes(StandardCharsets.UTF_8))))
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("sonde.txt")
            .build());

        assertThat(testee.match(mail))
            .isNull();
    }

    @Test
    void zipEntryMatchShouldBeCaseInsensitive() throws Exception {
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zip)) {
            zos.putNextEntry(new ZipEntry("INVOICE.EXE"));
            zos.write("content".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setMultipartWithBodyParts(MimeMessageBuilder.bodyPartBuilder()
                    .filename("invoice.zip")
                    .data(zip.toByteArray()))
                .build())
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("-z *.exe")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldMatchTheContentDispositionFileNameWhenTheContentTypeNameDiffers() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageUtil.mimeMessageFromString("Content-Type: application/octet-stream; name=\"invoice.pdf\"\r\n" +
                "Content-Disposition: attachment; filename=\"invoice.exe\"\r\n" +
                "\r\n" +
                "content\r\n"))
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("*.exe")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldLookupIntoZipNamedOnlyByTheContentDisposition() throws Exception {
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zip)) {
            zos.putNextEntry(new ZipEntry("x.exe"));
            zos.write("content".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageUtil.mimeMessageFromString("Content-Type: application/octet-stream; name=\"a.txt\"\r\n" +
                "Content-Disposition: attachment; filename=\"a.zip\"\r\n" +
                "Content-Transfer-Encoding: base64\r\n" +
                "\r\n" +
                Base64.getMimeEncoder().encodeToString(zip.toByteArray()) + "\r\n"))
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("-z *.exe")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldMatchInAttachedMessages() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageUtil.mimeMessageFromString("Content-Type: multipart/mixed; boundary=\"outer\"\r\n" +
                "\r\n" +
                "--outer\r\n" +
                "Content-Type: message/rfc822\r\n" +
                "\r\n" +
                "Content-Type: multipart/mixed; boundary=\"inner\"\r\n" +
                "\r\n" +
                "--inner\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "Content-Disposition: attachment; filename=\"x.exe\"\r\n" +
                "\r\n" +
                "content\r\n" +
                "--inner--\r\n" +
                "--outer--\r\n"))
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("*.exe")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldKeepWalkingWhenAnAttachedMessageCannotBeRead() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageUtil.mimeMessageFromString("Content-Type: multipart/mixed; boundary=\"outer\"\r\n" +
                "\r\n" +
                "--outer\r\n" +
                "Content-Type: message/rfc822\r\n" +
                "Content-Transfer-Encoding: x-unknown\r\n" +
                "\r\n" +
                "Subject: unreadable\r\n" +
                "\r\n" +
                "content\r\n" +
                "--outer\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "Content-Disposition: attachment; filename=\"x.exe\"\r\n" +
                "\r\n" +
                "content\r\n" +
                "--outer--\r\n"))
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("*.exe")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldMatchAPartWithAnUnknownCharset() throws Exception {
        Mail mail = FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageUtil.mimeMessageFromString("Content-Type: multipart/mixed; boundary=\"b\"\r\n" +
                "\r\n" +
                "--b\r\n" +
                "Content-Type: text/plain; charset=x-unknown\r\n" +
                "Content-Disposition: attachment; filename=\"x.exe\"\r\n" +
                "\r\n" +
                "content\r\n" +
                "--b--\r\n"))
            .build();

        AttachmentFileNameIs testee = new AttachmentFileNameIs();

        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("*.exe")
            .build());

        assertThat(testee.match(mail))
            .containsOnly(ANY_AT_JAMES);
    }

    private static byte[] largeZip(String lastEntryName) throws IOException {
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        byte[] zeros = new byte[1024 * 1024];
        try (ZipOutputStream zos = new ZipOutputStream(zip)) {
            zos.putNextEntry(new ZipEntry("a.txt"));
            for (int i = 0; i < 20; i++) {
                zos.write(zeros);
            }
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry(lastEntryName));
            zos.closeEntry();
        }
        return zip.toByteArray();
    }

    private static Collection<MailAddress> matchZip(byte[] content) throws Exception {
        AttachmentFileNameIs testee = new AttachmentFileNameIs();
        testee.init(FakeMatcherConfig.builder()
            .matcherName("AttachmentFileNameIs")
            .condition("-z *.exe")
            .build());
        return testee.match(FakeMail.builder()
            .name("mail")
            .recipient(ANY_AT_JAMES)
            .mimeMessage(MimeMessageBuilder.mimeMessageBuilder()
                .setMultipartWithBodyParts(MimeMessageBuilder.bodyPartBuilder()
                    .filename("sonde.zip")
                    .type("application/zip")
                    .data(content))
                .build())
            .build());
    }

    @Test
    void shouldFindTheEntryFollowingALargeOne() throws Exception {
        assertThat(matchZip(largeZip("b.exe"))).containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldNotMatchALargeZipWithoutMatchingEntry() throws Exception {
        // Matched if its entries were inflated to list them
        assertThat(matchZip(largeZip("b.txt"))).isNull();
    }

    @Test
    void shouldFindTheEntryOfATruncatedZip() throws Exception {
        byte[] content = zip("b.exe", "content".getBytes(StandardCharsets.UTF_8));

        assertThat(matchZip(Arrays.copyOf(content, content.length - 30))).containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldMatchATruncatedZipInflatingToTooMuch() throws Exception {
        byte[] content = largeZip("b.txt");

        assertThat(matchZip(Arrays.copyOf(content, content.length - 30))).containsOnly(ANY_AT_JAMES);
    }

    @Test
    void shouldNotMatchAFileThatIsNotAZip() throws Exception {
        assertThat(matchZip("not a zip".getBytes(StandardCharsets.UTF_8))).isNull();
    }

    @Test
    void shouldFindAnEntryOfTheFirstOfConcatenatedZips() throws Exception {
        byte[] first = zip("b.exe", "content".getBytes(StandardCharsets.UTF_8));
        byte[] second = zip("b.txt", "content".getBytes(StandardCharsets.UTF_8));

        assertThat(matchZip(Bytes.concat(first, second))).containsOnly(ANY_AT_JAMES);
    }
}
