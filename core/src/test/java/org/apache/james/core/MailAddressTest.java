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

package org.apache.james.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;

import nl.jqno.equalsverifier.EqualsVerifier;

class MailAddressTest {

    private static final String GOOD_LOCAL_PART = "\"quoted@local part\"";
    private static final String GOOD_QUOTED_LOCAL_PART = "\"quoted@local part\"@james.apache.org";
    private static final String GOOD_ADDRESS = "server-dev@james.apache.org";
    private static final Domain GOOD_DOMAIN = Domain.of("james.apache.org");

    private static Stream<Arguments> goodAddresses() {
        return Stream.of(
                GOOD_ADDRESS,
                GOOD_QUOTED_LOCAL_PART,
                "server-dev@james-apache.org",
                "local-part+details@example.com",
                "a&b@james-apache.org",
                "+details@example.com",
                "server-dev@[127.0.0.1]",
                "server.dev@james.apache.org",
                "\\.server-dev@james.apache.org",
                "Abc@10.42.0.1",
                "Abc.123@example.com",
                "user+mailbox/department=shipping@example.com",
                "user+mailbox@example.com",
                "\"Abc@def\"@example.com",
                "\"Fred Bloggs\"@example.com",
                "\"Joe.\\Blow\"@example.com",
                "!#$%&'*+-/=?^_`.{|}~@example.com")
            .map(Arguments::of);
    }

    private static Stream<Arguments> badAddresses() {
        return Stream.of(
                "",
                "server-dev",
                "server-dev@",
                "[]",
                "server-dev@[]",
                "server-dev@#",
                "quoted local-part@james.apache.org",
                "quoted@local-part@james.apache.org",
                "local-part.@james.apache.org",
                ".local-part@james.apache.org",
                "local-part@.james.apache.org",
                "local-part@james.apache.org.",
                "local-part@james.apache..org",
                "server-dev@-james.apache.org",
                "server-dev@james.apache.org-",
                "server-dev@#james.apache.org",
                "server-dev@#123james.apache.org",
                "server-dev@#-123.james.apache.org",
                "server-dev@james. apache.org",
                "server-dev@james\\.apache.org",
                "server-dev@[300.0.0.1]",
                "server-dev@[127.0.1]",
                "server-dev@[0127.0.0.1]",
                "server-dev@[127.0.1.1a]",
                "server-dev@[127\\.0.1.1]",
                "server-dev@#123",
                "server-dev@#123.apache.org",
                "server-dev@[127.0.1.1.1]",
                "server-dev@[127.0.1.-1]",
                "test@dom+ain.com",
                "\"a..b\"@domain.com", // jakarta.mail is unable to handle this so we better reject it
                "server-dev\\.@james.apache.org", // jakarta.mail is unable to handle this so we better reject it
                "a..b@domain.com",
                // Escaped control characters: a quoted-pair only allows %d32-126
                // (RFC 5321 quoted-pairSMTP), in both the dot-string and the quoted-string.
                "\\\r@domain.tld",
                "\\\n@domain.tld",
                "\\" + (char) 0 + "@domain.tld",
                "\\" + (char) 0x12 + "@domain.tld",
                "\\" + (char) 0x7F + "@domain.tld",
                "\"a\\\r\\\nb\"@domain.tld",
                // According to wikipedia these addresses are valid but as jakarta.mail is unable
                // to work with them we shall rather reject them (note that this is not breaking retro-compatibility)
                "Loïc.Accentué@voilà.fr8",
                "pelé@exemple.com",
                "δοκιμή@παράδειγμα.δοκιμή",
                "我買@屋企.香港",
                "二ノ宮@黒川.日本",
                "медведь@с-балалайкой.рф",
                "संपर्क@डाटामेल.भारत",
                "mail.allow\\,d@james.apache.org")
            .map(Arguments::of);
    }

    @ParameterizedTest
    @MethodSource("goodAddresses")
    void testGoodMailAddressString(String mailAddress) {
        assertThatCode(() -> new MailAddress(mailAddress))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"x@[1.2.3.4]@例え.jp", "x@[1.2.3.4]@example.com", "x@[1.2.3.4]garbage", "x@[1.2.3.4]>"})
    void domainLiteralFollowedByTextShouldBeRejected(String address) {
        assertThatThrownBy(() -> new MailAddress(address))
            .isInstanceOf(AddressException.class);
    }

    @ParameterizedTest
    @MethodSource("goodAddresses")
    void toInternetAddressShouldNoop(String mailAddress) throws Exception {
        assertThat(new MailAddress(mailAddress).toInternetAddress())
            .isNotEmpty();
    }

    @ParameterizedTest
    @MethodSource("badAddresses")
    void testBadMailAddressString(String mailAddress) {
        Assertions.assertThatThrownBy(() -> new MailAddress(mailAddress))
            .isInstanceOf(AddressException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"@example.com:alice@james.apache.org", "@a.example,@b.example:alice@james.apache.org"})
    void sourceRouteShouldBeIgnored(String address) throws AddressException {
        assertThat(new MailAddress(address).asString()).isEqualTo("alice@james.apache.org");
    }

    @ParameterizedTest
    @ValueSource(strings = {"@:alice@james.apache.org", "@a.example,:alice@james.apache.org", "@a.example alice@james.apache.org"})
    void malformedSourceRouteShouldBeRejected(String address) {
        assertThatThrownBy(() -> new MailAddress(address))
            .isInstanceOf(AddressException.class);
    }

    @Test
    void longSourceRouteShouldBeParsedInLinearTime() throws AddressException {
        String route = "@a.example,".repeat(100_000);

        assertThatThrownBy(() -> new MailAddress(route + "alice@james.apache.org"))
            .isInstanceOf(AddressException.class);
        assertThat(new MailAddress(route + "@b.example:alice@james.apache.org").asString())
            .isEqualTo("alice@james.apache.org");
    }

    @Test
    void testGoodMailAddressWithLocalPartAndDomain() {
        assertThatCode(() -> new MailAddress("local-part", "domain"))
            .doesNotThrowAnyException();
    }

    @Test
    void testBadMailAddressWithLocalPartAndDomain() {
        Assertions.assertThatThrownBy(() -> new MailAddress("local-part", "-domain"))
            .isInstanceOf(AddressException.class);
    }

    @Test
    void testMailAddressInternetAddress() {
        assertThatCode(() -> new MailAddress(new InternetAddress(GOOD_QUOTED_LOCAL_PART)))
            .doesNotThrowAnyException();
    }

    @Test
    void testGetDomain() throws AddressException {
        MailAddress a = new MailAddress(new InternetAddress(GOOD_ADDRESS));

        assertThat(a.getDomain()).isEqualTo(GOOD_DOMAIN);
    }

    @Test
    void testGetLocalPart() throws AddressException {
        MailAddress a = new MailAddress(new InternetAddress(GOOD_QUOTED_LOCAL_PART));

        assertThat(a.getLocalPart()).isEqualTo(GOOD_LOCAL_PART);
    }

    @Test
    void testToString() throws AddressException {
        MailAddress a = new MailAddress(new InternetAddress(GOOD_ADDRESS));

        assertThat(a.toString()).isEqualTo(GOOD_ADDRESS);
    }

    @Test
    void testToInternetAddress() throws AddressException {
        InternetAddress b = new InternetAddress(GOOD_ADDRESS);
        MailAddress a = new MailAddress(b);

        assertThat(a.toInternetAddress()).contains(b);
        assertThat(a.toString()).isEqualTo(GOOD_ADDRESS);
    }

    @Test
    void testEqualsObject() throws AddressException {
        MailAddress a = new MailAddress(GOOD_ADDRESS);
        MailAddress b = new MailAddress(GOOD_ADDRESS);

        assertThat(a).isNotNull().isEqualTo(b);
    }

    @Test
    void equalsShouldReturnTrueWhenBothNullSender() {
        assertThat(MailAddress.nullSender())
            .isEqualTo(MailAddress.nullSender());
    }

    @SuppressWarnings("deprecation")
    @Test
    void getMailSenderShouldReturnNullSenderWhenNullSender() {
        assertThat(MailAddress.getMailSender(MailAddress.NULL_SENDER_AS_STRING))
            .isEqualTo(MailAddress.nullSender());
    }

    @SuppressWarnings("deprecation")
    @Test
    void getMailSenderShouldReturnParsedAddressWhenNotNullAddress() throws Exception {
        assertThat(MailAddress.getMailSender(GOOD_ADDRESS))
            .isEqualTo(new MailAddress(GOOD_ADDRESS));
    }

    @SuppressWarnings("deprecation")
    @Test
    void equalsShouldReturnFalseWhenOnlyFirstMemberIsANullSender() {
        assertThat(MailAddress.getMailSender(GOOD_ADDRESS))
            .isNotEqualTo(MailAddress.nullSender());
    }

    @SuppressWarnings("deprecation")
    @Test
    void equalsShouldReturnFalseWhenOnlySecondMemberIsANullSender() {
        assertThat(MailAddress.nullSender())
            .isNotEqualTo(MailAddress.getMailSender(GOOD_ADDRESS));
    }

    @Test
    void shouldMatchBeanContract() {
        EqualsVerifier.forClass(MailAddress.class)
            .verify();
    }

    @ParameterizedTest
    @MethodSource("caseInsensitiveEqualAddresses")
    void equalAddressesShouldHaveTheSameHashCode(String address, String equalAddress) throws AddressException {
        MailAddress mailAddress = new MailAddress(address);
        MailAddress equalMailAddress = new MailAddress(equalAddress);

        assertThat(mailAddress).isEqualTo(equalMailAddress);
        assertThat(mailAddress.hashCode()).isEqualTo(equalMailAddress.hashCode());
    }

    static Stream<Arguments> caseInsensitiveEqualAddresses() {
        return Stream.of(
            Arguments.of("sam@domain.tld", "SAM@DOMAIN.TLD"),
            Arguments.of("\"ſam\"@domain.tld", "\"sam\"@domain.tld"),
            Arguments.of("\"ſam\"@domain.tld", "\"SAM\"@domain.tld"),
            Arguments.of("\"İzmir\"@domain.tld", "\"izmir\"@domain.tld"),
            Arguments.of("\"İzmir\"@domain.tld", "\"Izmir\"@domain.tld"),
            Arguments.of("\"ſam x\"@domain.tld", "\"SAM X\"@domain.tld"));
    }

    @Test
    void nullSenderShouldHaveAStableHashCode() {
        assertThat(MailAddress.nullSender().hashCode())
            .isEqualTo(MailAddress.nullSender().hashCode());
    }

    @Test
    void getLocalPartDetailsShouldReturnDetails() throws AddressException {
        MailAddress mailAddress = new MailAddress("address+details@example.com");
        assertThat(mailAddress.getLocalPartDetails("+")).contains("details");
    }

    @Test
    void getLocalPartDetailsShouldReturnEmptyWhenNone() throws AddressException {
        MailAddress mailAddress = new MailAddress("address@example.com");
        assertThat(mailAddress.getLocalPartDetails("+")).isEmpty();
    }

    @Test
    void getLocalPartDetailsShouldReturnEmptyWhenEmpty() throws AddressException {
        MailAddress mailAddress = new MailAddress("address+@example.com");
        assertThat(mailAddress.getLocalPartDetails("+")).contains("");
    }

    @Test
    void getLocalPartDetailsShouldReturnDetailsIncludingOtherOccurencesOfDelimiter() throws AddressException {
        MailAddress mailAddress = new MailAddress("address+de+tails@example.com");
        assertThat(mailAddress.getLocalPartDetails("+")).contains("de+tails");
    }

    @Test
    void getLocalPartDetailsShouldReturnEmptyWhenAddressStartsWithDelimiter() throws AddressException {
        MailAddress mailAddress = new MailAddress("+details@example.com");
        assertThat(mailAddress.getLocalPartDetails("+")).isEmpty();
    }

    @Test
    void getLocalPartDetailsShouldReturnDetailsWhenMultipleCharacterDelimiter() throws AddressException {
        MailAddress mailAddress = new MailAddress("localpart--details@example.com");
        assertThat(mailAddress.getLocalPartDetails("--")).contains("details");
    }

    @Test
    void getLocalPartDetailsShouldBePreciseWithMultipleCharacterDelimiter() throws AddressException {
        MailAddress mailAddress = new MailAddress("localpart---details@example.com");
        assertThat(mailAddress.getLocalPartDetails("--")).contains("-details");
    }

    @Test
    void stripDetailsShouldWork() throws AddressException {
        MailAddress mailAddress = new MailAddress("localpart+details@example.com");
        assertThat(mailAddress.stripDetails("+")).isEqualTo("localpart@example.com");
    }

    @Test
    void stripDetailsShouldReturnTheSameWhenNoDetails() throws AddressException {
        MailAddress mailAddress = new MailAddress("address@example.com");
        assertThat(mailAddress.stripDetails("+")).isEqualTo("address@example.com");
    }

    @Test
    void stripDetailsShouldRemoveSeparatorWhenEmptyDetails() throws AddressException {
        MailAddress mailAddress = new MailAddress("address+@example.com");
        assertThat(mailAddress.stripDetails("+")).isEqualTo("address@example.com");
    }

    @Test
    void stripDetailsShouldStripAllDetailsWhenSeveralOccurencesOfSeparator() throws AddressException {
        MailAddress mailAddress = new MailAddress("address+de+tails@example.com");
        assertThat(mailAddress.stripDetails("+")).isEqualTo("address@example.com");
    }

    @Test
    void stripDetailsShouldReturnTheSameWhenAddressStartsWithDelimiter() throws AddressException {
        MailAddress mailAddress = new MailAddress("+details@example.com");
        assertThat(mailAddress.stripDetails("+")).isEqualTo("+details@example.com");
    }

    @Test
    void stripDetailsShouldWorkWhenMultipleCharacterDelimiter() throws AddressException {
        MailAddress mailAddress = new MailAddress("localpart--details@example.com");
        assertThat(mailAddress.stripDetails("--")).isEqualTo("localpart@example.com");
    }

    @Test
    void stripDetailsShouldBePreciseWithMultipleCharacterDelimiter() throws AddressException {
        MailAddress mailAddress = new MailAddress("localpart---details@example.com");
        assertThat(mailAddress.stripDetails("--")).isEqualTo("localpart@example.com");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\\-@domain.tld", "a\\-b@domain.tld", "\"a-b\"@domain.tld"})
    void stripDetailsShouldIgnoreEscapedOrQuotedSeparator(String address) throws AddressException {
        MailAddress mailAddress = new MailAddress(address);

        assertThat(mailAddress.stripDetails("-").asString()).isEqualTo(address);
        assertThat(mailAddress.getLocalPartDetails("-")).isEmpty();
    }

    @Test
    void stripDetailsShouldIgnoreASeparatorFollowingADot() throws AddressException {
        MailAddress mailAddress = new MailAddress("bob.+tag@example.com");

        assertThat(mailAddress.stripDetails("+").asString()).isEqualTo("bob.+tag@example.com");
    }

    @Test
    void stripDetailsShouldStripAfterAnEscapedSeparator() throws AddressException {
        MailAddress mailAddress = new MailAddress("a\\-b-details@domain.tld");

        assertThat(mailAddress.stripDetails("-").asString()).isEqualTo("a\\-b@domain.tld");
        assertThat(mailAddress.getLocalPartDetails("-")).contains("details");
    }

    @Test
    void compareToShouldBeConsistentWithEquals() throws AddressException {
        ImmutableList<MailAddress> addresses = ImmutableList.of(
            MailAddress.nullSender(),
            new MailAddress("bob@domain.tld"),
            new MailAddress("BOB@domain.tld"),
            new MailAddress("bob@DOMAIN.tld"),
            new MailAddress("bob@other.tld"),
            new MailAddress("alice@domain.tld"),
            new MailAddress("\"ſam\"@domain.tld"),
            new MailAddress("\"SAM\"@domain.tld"),
            new MailAddress("\"İzmir\"@domain.tld"),
            new MailAddress("\"izmir\"@domain.tld"),
            new MailAddress("\"µ\"@domain.tld"),
            new MailAddress("\"μ\"@domain.tld"),
            new MailAddress("\"ß\"@domain.tld"),
            new MailAddress("\"ẞ\"@domain.tld"),
            new MailAddress("ss@domain.tld"),
            new MailAddress("\"ÿ\"@domain.tld"),
            new MailAddress("\"Ÿ\"@domain.tld"),
            // Deseret letters, upper then lower case: outside the basic multilingual plane
            new MailAddress("\"" + Character.toString(0x10400) + "\"@domain.tld"),
            new MailAddress("\"" + Character.toString(0x10428) + "\"@domain.tld"));

        assertThat(Lists.cartesianProduct(addresses, addresses))
            .allSatisfy(pair -> {
                MailAddress first = pair.get(0);
                MailAddress second = pair.get(1);
                assertThat(first.compareTo(second) == 0).isEqualTo(first.equals(second));
                assertThat(Integer.signum(first.compareTo(second))).isEqualTo(-Integer.signum(second.compareTo(first)));
            });
    }

    @Test
    void compareToShouldOrderByLocalPartThenByDomain() throws AddressException {
        assertThat(Stream.of(
                new MailAddress("bob@a.tld"),
                new MailAddress("Alice@b.tld"),
                MailAddress.nullSender(),
                new MailAddress("alice@a.tld"))
            .sorted())
            .containsExactly(
                MailAddress.nullSender(),
                new MailAddress("alice@a.tld"),
                new MailAddress("Alice@b.tld"),
                new MailAddress("bob@a.tld"));
    }
}
