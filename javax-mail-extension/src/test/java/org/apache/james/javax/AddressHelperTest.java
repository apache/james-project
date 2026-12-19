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

package org.apache.james.javax;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import jakarta.mail.internet.InternetAddress;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.base.CharMatcher;
import com.google.common.base.Strings;

class AddressHelperTest {
    private static final String ADDRESSES = Strings.repeat("\"Doe, Jane\" <jane@james.org>, ", 1000);

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "bob@james.org",
        "Bob <bob@james.org>, \"Doe, Jane\" <jane@james.org>",
        "=?UTF-8?Q?Ren=C3=A9?= <rene@james.org>",
        "bob@james.org (Bob)",
        "Team: bob@james.org, jane@james.org;, rene@james.org",
        "undisclosed-recipients:;",
        "Bob <bob@james.org>, Jane <jane@james.org",
        "\"Bob <bob@james.org>, jane@james.org",
        "bob@james.org jane@james.org",
        "bob@james.org; jane@james.org",
        "bob.@james.org"})
    void parseHeaderShouldGiveTheResultOfTheNonStrictParsingOfHeadersWithFewDelimiters(String header) throws Exception {
        assertThat(asStrings(AddressHelper.parseHeader(header)))
            .isEqualTo(asStrings(InternetAddress.parseHeader(header, false)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "bob@james.org",
        "=?UTF-8?Q?Ren=C3=A9?= <rene@james.org>",
        "bob@james.org (Bob)",
        "\"bob@james.org\" <bob>",
        "(bob@james.org) bob",
        "undisclosed-recipients:;",
        "Team: bob@james.org, jane@james.org;, rene@james.org"})
    void parseHeaderShouldGiveTheResultOfTheNonStrictParsingOfLongValidHeaders(String end) throws Exception {
        String header = ADDRESSES + end;
        assertThat(CharMatcher.anyOf("(<[\"").countIn(header)).isGreaterThan(AddressHelper.MAX_UNCLOSED_DELIMITERS);

        assertThat(asStrings(AddressHelper.parseHeader(header)))
            .isEqualTo(asStrings(InternetAddress.parseHeader(header, false)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "bob.@james.org, ",
        "Bob <bob@james.org, ",
        "Bob (sales <bob@james.org>, ",
        "\"bob smith\"@james.org, bob smith@james.org, ",
        "bob@[IPv6:::1]; rene@james.org (it\"s me); ",
        "Team: bob@james.org, rene@james.org;, bob.@james.org, ",
        "bob@james.org rene@james.org, "})
    void parseHeaderShouldGiveTheResultOfTheNonStrictParsingOfLongMalformedHeaders(String malformed) throws Exception {
        assertThatParsingIsTheNonStrictOne(malformed + ADDRESSES);
        assertThatParsingIsTheNonStrictOne(ADDRESSES + malformed);
        assertThatParsingIsTheNonStrictOne(ADDRESSES + malformed + ADDRESSES);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"Doe; Jane\" <jane@james.org>; bob@james.org; ",
        "bob.@james.org (Smith, Bob), jane@james.org (Doe, Jane), ",
        "\"a>, rene@james.org, b\" <bob.@james.org>, jane@james.org, ",
        "\"a \\\" >, b\" <bob.@james.org>, ",
        "bob.@james.org, jane@james.org (Doe <jd>, Jane), ",
        "<bob@james.org>:, jane@james.org (Doe), ",
        "\"Doe, Jane\" <\"a>b\"@james.org>, ",
        "<jane@james.org> ",
        "=?UTF-8?Q?Ren=C3=A9?= <rene.@james.org> ,\r\n "})
    void parseHeaderShouldGiveTheResultOfTheNonStrictParsingOfManyAddresses(String addresses) throws Exception {
        assertThatParsingIsTheNonStrictOne(Strings.repeat(addresses, 3000));
    }

    @ParameterizedTest
    @ValueSource(strings = {"(", "<", "[", "<bob@james.org>, ", "(\\)<"})
    void parseHeaderShouldNotGiveTheAddressesOfAQuoteWithManyDelimiters(String part) throws Exception {
        String quoted = Strings.repeat(part, 600) + ", rene@james.org, ";

        assertThatParsingIsTheNonStrictOne("\"" + quoted + "\" <bob@james.org>, <jane@james.org>, \"x\" <alice@james.org>");
        assertThatParsingIsTheNonStrictOne(Strings.repeat("Bob (sales <bob@james.org>, ", 100) + "\"" + quoted + "\" <bob@james.org>");
    }

    @Test
    void parseHeaderShouldNotGiveTheAddressesOfACommentWithManyDelimiters() throws Exception {
        assertThatParsingIsTheNonStrictOne("(" + Strings.repeat("(a) \\) \"<[", 600) + ", rene@james.org, ) <bob@james.org>, <jane@james.org>");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Bob (sales <bob@james.org>, ",
        "Bob (sales bob@james.org, \"Doe, Jane\" <jane@james.org>; ",
        "Team: Bob (sales <bob@james.org>, rene@james.org;, "})
    void parseHeaderShouldGiveTheResultOfTheNonStrictParsingOfManyUnclosedDelimiters(String addresses) throws Exception {
        assertThatParsingIsTheNonStrictOne(Strings.repeat(addresses, 1000));
    }

    @Test
    void parseHeaderShouldGiveTheAddressesFollowingAQuoteThatIsNotClosed() throws Exception {
        assertThatParsingIsTheNonStrictOne("\"Bob <bob@james.org>, " + Strings.repeat("Jane <jane@james.org>, ", 3000));
    }

    @ParameterizedTest
    @ValueSource(strings = {", ", " "})
    void parseHeaderShouldGiveAllTheMembersOfAGroupStartingWithAQuoteThatIsNotClosed(String separator) throws Exception {
        List<String> members = IntStream.range(0, 3000)
            .mapToObj(i -> "user" + i + "@james.org")
            .toList();

        InternetAddress[] addresses = AddressHelper.parseHeader("Team: \"Bob <bob@james.org>, "
            + members.stream().map(member -> "<" + member + ">").collect(Collectors.joining(separator)) + ";");

        assertThat(addresses[0].isGroup()).isTrue();
        assertThat(Stream.concat(Arrays.stream(addresses[0].getGroup(false)), Arrays.stream(addresses).skip(1))
                .map(InternetAddress::getAddress))
            .containsAll(members);
    }

    @Test
    void parseHeaderShouldGiveAllTheMembersOfAGroupOfALongMalformedHeader() throws Exception {
        String members = IntStream.range(0, 3000)
            .mapToObj(i -> "<user" + i + "@james.org>")
            .collect(Collectors.joining(", "));

        InternetAddress[] addresses = AddressHelper.parseHeader("Team: " + members + ";, <bob.@james.org>");

        assertThat(addresses[0].isGroup()).isTrue();
        assertThat(Stream.concat(Arrays.stream(addresses[0].getGroup(false)), Arrays.stream(addresses).skip(1))
                .map(address -> "<" + address.getAddress() + ">")
                .collect(Collectors.joining(", ")))
            .isEqualTo(members + ", <bob.@james.org>");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Team:;",
        "Team: bob@james.org, Jane <jane@james.org>;",
        "\"a:b\"Team: bob@james.org;"})
    void parseGroupShouldGiveTheMembers(String header) throws Exception {
        InternetAddress group = InternetAddress.parseHeader(header, false)[0];

        assertThat(asStrings(AddressHelper.parseGroup(group)))
            .isEqualTo(asStrings(group.getGroup(false)));
    }

    @Test
    void parseGroupShouldNotReadALongGroupAgainForEachUnclosedDelimiter() throws Exception {
        InternetAddress group = InternetAddress.parseHeader("\"a:" + Strings.repeat("(", 1024 * 1024) + "\"Team: bob@james.org;", true)[0];
        assertThat(group.isGroup()).isTrue();

        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> AddressHelper.parseGroup(group));
    }

    private static void assertThatParsingIsTheNonStrictOne(String header) throws Exception {
        assertThat(CharMatcher.anyOf("(<[\"").countIn(header)).isGreaterThan(AddressHelper.MAX_UNCLOSED_DELIMITERS);
        assertThat(asStrings(AddressHelper.parseHeader(header)))
            .isEqualTo(asStrings(InternetAddress.parseHeader(header, false)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"<", "(", "\"", "[", "a <", "<\"", "a@james.org (", "<a@james.org>,("})
    void parseHeaderShouldNotReadALongHeaderAgainForEachUnclosedDelimiter(String part) {
        String header = Strings.repeat(part, 1024 * 1024 / part.length());

        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> AddressHelper.parseHeader(header));
    }

    static Stream<Arguments> readMailboxesShouldReadTheHeaderAsMime4jDoes() {
        return Stream.of(
            arguments("", List.of()),
            arguments("bob@james.org", List.of("bob@james.org")),
            arguments("<bob@james.org>", List.of("bob@james.org")),
            arguments("Bob <bob@james.org>", List.of("Bob <bob@james.org>")),
            arguments("Bob Smith <bob@james.org>, jane@james.org", List.of("Bob Smith <bob@james.org>", "jane@james.org")),
            arguments("\"Doe, Jane\" <jane@james.org>", List.of("\"Doe, Jane\" <jane@james.org>")),
            arguments("Bob\r\n <bob@james.org>,\r\n jane@james.org", List.of("Bob <bob@james.org>", "jane@james.org")),
            arguments("=?UTF-8?Q?Ren=C3=A9?= <rene@james.org>", List.of("René <rene@james.org>")),
            arguments("=?ISO-8859-1?B?UmVu6Q==?= =?UTF-8?Q?_Dupr=C3=A9?= <rene@james.org>", List.of("René Dupré <rene@james.org>")),
            arguments("René <rené@james.org>, bob@james.org", List.of("René <rené@james.org>", "bob@james.org")),
            arguments("Bob", List.of("Bob")),
            arguments("<>", List.of("")),
            arguments(", bob@james.org,,", List.of("bob@james.org")),
            arguments("Team: Bob <bob@james.org>, jane@james.org;, rene@james.org", List.of("Bob <bob@james.org>", "jane@james.org", "rene@james.org")),
            arguments("undisclosed-recipients:;", List.of()),
            // The readings below are not the ones of the non strict parsing of jakarta.mail
            arguments("bob@james.org (Bob)", List.of("bob@james.org")),
            arguments("bob@james.org; jane@james.org", List.of("<\"bob@james.org;jane@james.org\">")),
            arguments("bob@james.org <bob@james.org>", List.of("<\"bob@james.org<bob@james.org>\">")),
            arguments("'bob@james.org' <bob@james.org>", List.of("<\"'bob@james.org'<bob@james.org>\">")),
            arguments("\"a, b\"@james.org", List.of("<\"a, b\"@james.org>")),
            arguments("Bob <bob@james.org", List.of("Bob <bob@james.org>")),
            arguments("Bob (sales <bob@james.org>", List.of("Bob")));
    }

    @ParameterizedTest
    @MethodSource
    void readMailboxesShouldReadTheHeaderAsMime4jDoes(String header, List<String> expected) {
        assertThat(AddressHelper.readMailboxesAsStrings(header))
            .containsExactlyElementsOf(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<", "(", "\"", "[", "a <", "<\"", "a@james.org (", "<a@james.org>,(", ":", "a:b;", "é"})
    void readMailboxesShouldNotReadALongHeaderAgainForEachUnclosedDelimiter(String part) {
        String header = Strings.repeat(part, 1024 * 1024 / part.length());

        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> AddressHelper.readMailboxesAsStrings(header).count());
    }

    static Stream<Arguments> readMailboxesAsStringsShouldQuoteTheNamesWithSpecialCharacters() {
        return Stream.of(
            arguments("\"Dupré, René\" <bob@james.org>", "\"Dupré, René\" <bob@james.org>"),
            arguments("=?UTF-8?B?RHVwcsOpLCBSZW7DqQ==?= <bob@james.org>", "\"Dupré, René\" <bob@james.org>"),
            arguments("=?UTF-8?Q?Dupr=C3=A9=2C_Ren=C3=A9?= <bob@james.org>", "\"Dupré, René\" <bob@james.org>"),
            arguments("=?UTF-8?Q?Dupr=C3=A9_Ren=C3=A9?= <bob@james.org>", "Dupré René <bob@james.org>"),
            arguments("\"bob@james.org\" <bob@james.org>", "\"bob@james.org\" <bob@james.org>"),
            arguments("\"René; Bob\" <bob@james.org>", "\"René; Bob\" <bob@james.org>"),
            arguments("\"René <x\" <bob@james.org>", "\"René <x\" <bob@james.org>"),
            arguments("\"J. Dupré\" <bob@james.org>", "\"J. Dupré\" <bob@james.org>"),
            arguments("\"René \\\"Bob\\\" \\\\ D\" <bob@james.org>", "\"René \\\"Bob\\\" \\\\ D\" <bob@james.org>"),
            arguments("=?UTF-8?Q?Ren=C3=A9=0D=0ABcc=3A_x?= <bob@james.org>", "\"René Bcc: x\" <bob@james.org>"),
            arguments("=?UTF-8?B?UmVuw6kN?= <bob@james.org>", "René <bob@james.org>"),
            arguments("\"\" <bob@james.org>", "bob@james.org"),
            arguments("=?UTF-8?Q?Bob_=3Cbob=40james.org=3E?=", "<\"Bob <bob@james.org>\">"),
            arguments("=?UTF-8?Q?Dupr=C3=A9=2C_Ren=C3=A9?=", "<\"Dupré, René\">"),
            arguments("=?UTF-8?Q?Ren=C3=A9?=", "René"),
            arguments("\"john doe\"@james.org", "<\"john doe\"@james.org>"),
            arguments("<bob@james.org>", "bob@james.org"),
            arguments("Team: \"Dupré, René\" <bob@james.org>;", "\"Dupré, René\" <bob@james.org>"));
    }

    @ParameterizedTest
    @MethodSource
    void readMailboxesAsStringsShouldQuoteTheNamesWithSpecialCharacters(String header, String expected) {
        assertThat(AddressHelper.readMailboxesAsStrings(header)).containsExactly(expected);
    }

    @ParameterizedTest
    @MethodSource("readMailboxesAsStringsShouldQuoteTheNamesWithSpecialCharacters")
    void readMailboxesShouldReadTheSameNameAndAddressAgain(String header, String written) {
        InternetAddress expected = AddressHelper.readMailboxes(header)[0];

        InternetAddress[] read = AddressHelper.readMailboxes(written);

        assertThat(read).hasSize(1);
        assertThat(read[0].getAddress()).isEqualTo(expected.getAddress());
        assertThat(Strings.nullToEmpty(read[0].getPersonal()))
            .isEqualTo(Strings.nullToEmpty(expected.getPersonal()).replace("\r\n", " ").strip());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"boss@james.org>, <x\"@evil.com", "\"boss@james.org> x\"@evil.com", "\"boss@james.org (\"@evil.com",
        "\"a\\\"b\\\\c\"@evil.com", "\"a b\"@evil.com", "\"a..b\"@evil.com", "\".a\"@evil.com", "\"a.\"@evil.com", "\"\"@evil.com",
        "x@[127.0.0.1]", "x@[IPv6:::1]", "x@[evil.com>, <boss@james.org]", "Bob <x@evil.com)>", "\"boss@james.org ", "\"a, b"})
    void readMailboxesAsStringsShouldGiveTheSameAddressOnceReadAgain(String header) {
        assertSameAddressesOnceReadAgain(header);
    }

    @Test
    void readMailboxesAsStringsShouldGiveTheSameAddressesOnceReadAgainWhateverTheHeader() {
        List<String> parts = List.of("boss@james.org", "x", "evil.com", "<", ">", "(", ")", ",", ";", ":", "\"", "@", "\\", " ", ".", "[", "]",
            "\t", "é", "'", "\0", "=?UTF-8?Q?boss=40james.org=3E,_=3Cx?=");
        List<String> patterns = List.of("%s", "\"%s\"@evil.com", "Bob <x@%s>", "\"%s\" <x@evil.com>");
        Random random = new Random(42);

        for (int i = 0; i < 20_000; i++) {
            String value = random.ints(1 + random.nextInt(12), 0, parts.size())
                .mapToObj(parts::get)
                .collect(Collectors.joining());
            assertSameAddressesOnceReadAgain(String.format(patterns.get(i % patterns.size()), value));
        }
    }

    private static void assertSameAddressesOnceReadAgain(String header) {
        List<String> written = AddressHelper.readMailboxesAsStrings(header).toList();
        InternetAddress[] expected = AddressHelper.readMailboxes(header);

        assertThat(written).hasSameSizeAs(expected);
        for (int i = 0; i < expected.length; i++) {
            // A mailbox without @ is not an address: the spaces around the dots of a name are not kept
            if (expected[i].getAddress().contains("@")) {
                assertThat(AddressHelper.readMailboxes(written.get(i)))
                    .as("%s read from %s", written.get(i), header)
                    .extracting(InternetAddress::getAddress)
                    .containsExactly(expected[i].getAddress());
            }
        }
    }

    private static String asStrings(InternetAddress[] addresses) {
        return Arrays.toString(addresses);
    }
}
