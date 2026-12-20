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

package org.apache.james.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import jakarta.mail.Address;
import jakarta.mail.Message.RecipientType;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.util.SharedByteArrayInputStream;

import org.apache.james.javax.AddressHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.common.base.Strings;

class MimeMessageWrapperAddressesTest {
    interface Read {
        Object apply(MimeMessage message) throws MessagingException;
    }

    private static final List<String> VALUES = List.of(
        "",
        " ",
        ",",
        "bob",
        "bob@james.org",
        "Bob <bob@james.org>",
        "Bob <>",
        "<>",
        "bob.@james.org",
        "bob..smith@james.org",
        "bob@james..org",
        "bob@james.org.",
        "bob@",
        "@james.org",
        "bob@james_mail.org",
        "bob@james.org, ",
        "bob@james.org,, jane@james.org",
        "bob@james.org; jane@james.org",
        "bob@james.org jane@james.org",
        "bob smith@james.org",
        "Bob Smith bob@james.org",
        "<bob@james.org> Bob Smith",
        "<bob@james.org> jane@james.org",
        "Bob <bob@james.org",
        "Bob bob@james.org>",
        "<<bob@james.org>>",
        "Bob <mailto:bob@james.org>",
        "bob@james.org <bob@james.org>",
        "\"bob@james.org\" <jane@james.org>",
        "\"Bob <bob@james.org>, jane@james.org",
        "Bob\" <bob@james.org>, jane@james.org",
        "\"Bob \\\"Smith\\\"\" <bob@james.org>",
        "'bob@james.org'",
        "Bob (sales <bob@james.org>",
        "Bob sales) <bob@james.org>",
        "bob@james.org (Bob), jane@james.org (Jane",
        "Smith, Bob <bob@james.org>",
        "bob@[127.0.0.1]",
        "bob@[127.0.0.1",
        "Bob [sales] <bob@james.org>",
        "=?UTF-8?Q?Ren=C3=A9?= <rene@james.org>",
        "=?UTF-8?Q?Smith,_Bob? <bob@james.org>",
        "René <rené@james.org>",
        "undisclosed-recipients:;",
        "undisclosed-recipients: ;",
        "Team: bob@james.org, jane@james.org;",
        "Team: bob@james.org, jane@james.org",
        "Team: bob@james.org, jane.@james.org;, rene@james.org",
        "bob@james.org\r\n jane@james.org",
        "Bob\r\n\t<bob@james.org>,\r\n Jane <jane@james.org>",
        "bob@james.org\r\nFrom: jane@james.org\r\nReply-To: rene@james.org\r\nTo: jane@james.org",
        Strings.repeat("\"Doe, Jane\" <jane@james.org>, ", 100) + "\"Bob <bob@james.org>, jane.@james.org (Jane",
        Strings.repeat("\"Doe, Jane\" <jane.@james.org>,\r\n ", 1000) + "bob@james.org");

    private static final List<String> WELL_FORMED_VALUES = List.of(
        "bob@james.org",
        "Bob <bob@james.org>",
        "Bob <bob@james.org>, jane@james.org",
        "\"Smith, Bob\" <bob@james.org>",
        "\"Bob \\\"Smith\\\"\" <bob@james.org>",
        "=?UTF-8?Q?Ren=C3=A9?= <rene@james.org>",
        "Bob\r\n\t<bob@james.org>,\r\n Jane <jane@james.org>",
        Strings.repeat("\"Doe, Jane\" <jane@james.org>, ", 100) + "bob@james.org");

    private static final List<String> NAMES = List.of("From", "Sender", "Reply-To", "To", "Cc", "Bcc", "Newsgroups", "Subject");

    static Stream<Arguments> strictAddressesShouldBeTheOnesOfJakartaMail() {
        return NAMES.stream()
            .flatMap(name -> VALUES.stream()
                .map(value -> Arguments.of(name, value)));
    }

    @ParameterizedTest
    @MethodSource
    void strictAddressesShouldBeTheOnesOfJakartaMail(String name, String value) throws Exception {
        String message = name + ": " + value + "\r\nSender: rene@james.org\r\n\r\nbody";
        Session session = session("true");

        assertThat(addresses(wrapper(session, message)))
            .isEqualTo(addresses(new MimeMessage(session, asStream(message))));
    }

    static Stream<Arguments> nonStrictAddressesShouldBeTheOnesOfJakartaMailForWellFormedHeaders() {
        return NAMES.stream()
            .flatMap(name -> WELL_FORMED_VALUES.stream()
                .map(value -> Arguments.of(name, value)));
    }

    @ParameterizedTest
    @MethodSource
    void nonStrictAddressesShouldBeTheOnesOfJakartaMailForWellFormedHeaders(String name, String value) throws Exception {
        String message = name + ": " + value + "\r\nSender: rene@james.org\r\n\r\nbody";
        Session session = session("false");

        assertThat(addresses(wrapper(session, message)))
            .isEqualTo(addresses(new MimeMessage(session, asStream(message))));
    }

    static Stream<String> nonStrictAddressesShouldBeTheMailboxesMime4jReads() {
        return VALUES.stream();
    }

    @ParameterizedTest
    @MethodSource
    void nonStrictAddressesShouldBeTheMailboxesMime4jReads(String value) throws Exception {
        String message = "To: " + value + "\r\n\r\nbody";
        String header = new MimeMessage(session("false"), asStream(message)).getHeader("To", ",");

        assertThat(asString(m -> m.getRecipients(RecipientType.TO), wrapper(session("false"), message)))
            .isEqualTo(Arrays.stream(AddressHelper.readMailboxes(header))
                .map(MimeMessageWrapperAddressesTest::asString)
                .toList()
                .toString());
    }

    static Stream<Arguments> nonStrictAddressesShouldReadMalformedHeadersAsMime4jDoes() {
        return Stream.of(
            Arguments.of("bob@james.org (Bob)", List.of("bob@james.org")),
            Arguments.of("Bob <bob@james.org", List.of("Bob <bob@james.org>")),
            Arguments.of("Jane Doe (Sales) <jane@james.org>", List.of("Jane Doe <jane@james.org>")),
            Arguments.of("bob@james.org; jane@james.org", List.of("<\"bob@james.org;jane@james.org\">")),
            Arguments.of("Bob <bob@james.org>, Jane <jane@james.org", List.of("Bob <bob@james.org>", "Jane <jane@james.org>")));
    }

    @ParameterizedTest
    @MethodSource
    void nonStrictAddressesShouldReadMalformedHeadersAsMime4jDoes(String value, List<String> expected) throws Exception {
        String message = "To: " + value + "\r\n\r\nbody";

        assertThat(Arrays.stream(wrapper(session("false"), message).getRecipients(RecipientType.TO)).map(Address::toString))
            .containsExactlyElementsOf(expected);
    }

    @Test
    void nonStrictAddressesShouldGiveTheMembersOfTheGroups() throws Exception {
        String message = "To: Team: bob@james.org, Jane <jane@james.org>;, rene@james.org\r\nCc: undisclosed-recipients:;\r\n\r\nbody";
        MimeMessage wrapper = wrapper(session("false"), message);

        assertThat(Arrays.stream(wrapper.getRecipients(RecipientType.TO)).map(Address::toString))
            .containsExactly("bob@james.org", "Jane <jane@james.org>", "rene@james.org");
        assertThat(wrapper.getRecipients(RecipientType.CC)).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("strictAddressesShouldBeTheOnesOfJakartaMail")
    void nonStrictAddressesShouldNotFail(String name, String value) throws Exception {
        String message = name + ": " + value + "\r\nSender: rene@james.org\r\n\r\nbody";

        assertThat(addresses(wrapper(session("false"), message)))
            .noneMatch(addresses -> addresses.startsWith("jakarta.mail"));
    }

    @Test
    void addressesOfLongHeadersShouldNotBeReadAgainForEachUnclosedDelimiter() {
        String message = "Reply-To: " + Strings.repeat(Strings.repeat("(", 900) + "\r\n ", 1024) + "\r\n\r\nbody";

        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> wrapper(session("false"), message).getReplyTo());
    }

    private static Session session(String strict) {
        Properties properties = new Properties();
        properties.put("mail.mime.address.strict", strict);
        // MimeMessageWrapper always reads the headers as UTF-8
        properties.put("mail.mime.allowutf8", "true");
        return Session.getInstance(properties);
    }

    private static MimeMessageWrapper wrapper(Session session, String message) {
        return new MimeMessageWrapper(session, new MimeMessageSource() {
            @Override
            public String getSourceId() {
                return "id";
            }

            @Override
            public InputStream getInputStream() {
                return asStream(message);
            }
        });
    }

    private static InputStream asStream(String message) {
        return new SharedByteArrayInputStream(message.getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> addresses(MimeMessage message) {
        return Stream.<Read>of(
                MimeMessage::getFrom,
                MimeMessage::getSender,
                MimeMessage::getReplyTo,
                MimeMessage::getAllRecipients,
                m -> m.getRecipients(RecipientType.TO),
                m -> m.getRecipients(RecipientType.CC),
                m -> m.getRecipients(RecipientType.BCC),
                m -> m.getRecipients(MimeMessage.RecipientType.NEWSGROUPS))
            .map(read -> asString(read, message))
            .toList();
    }

    private static String asString(Read read, MimeMessage message) {
        try {
            return switch (read.apply(message)) {
                case null -> "none";
                case Address[] addresses -> Arrays.stream(addresses)
                    .map(MimeMessageWrapperAddressesTest::asString)
                    .toList()
                    .toString();
                case Object address -> asString((Address) address);
            };
        } catch (MessagingException e) {
            return e.toString();
        }
    }

    private static String asString(Address address) {
        if (address instanceof InternetAddress internetAddress) {
            return internetAddress.getAddress() + "|" + internetAddress.getPersonal() + "|" + internetAddress;
        }
        return address.toString();
    }
}
