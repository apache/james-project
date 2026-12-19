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

package org.apache.james.jmap.mailet.filter;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.james.javax.AddressHelper;
import org.apache.james.jmap.api.filtering.Rule;
import org.apache.james.jmap.mail.Keyword;
import org.apache.james.mime4j.codec.DecodeMonitor;
import org.apache.james.mime4j.dom.address.AddressList;
import org.apache.james.mime4j.dom.address.Mailbox;
import org.apache.james.mime4j.field.DateTimeFieldLenientImpl;
import org.apache.james.mime4j.field.address.LenientAddressParser;
import org.apache.james.mime4j.stream.RawField;
import org.apache.james.mime4j.util.MimeUtil;
import org.apache.james.util.DurationParser;
import org.apache.james.util.OptionalUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableMap;

import scala.util.Either;

public interface ContentMatcher {

    class AddressHeader {
        private static final Logger LOGGER = LoggerFactory.getLogger(AddressHeader.class);

        private final Optional<String> name;
        private final Optional<String> personal;
        private final Optional<String> address;
        private final String fullAddress;

        private AddressHeader(String fullAddress) {
            this.fullAddress = fullAddress;
            Optional<InternetAddress> internetAddress = parseFullAddress();
            this.address = internetAddress.map(InternetAddress::getAddress);
            this.name = internetAddress.map(InternetAddress::getPersonal);
            this.personal = name
                .or(() -> address)
                .or(() -> Optional.of(fullAddress));
        }

        @VisibleForTesting
        public Optional<InternetAddress> parseFullAddress() {
            try {
                return Optional.of(new InternetAddress(fullAddress));
            } catch (AddressException ignored) {
                try {
                    return parseFullAddressUsingMime4J();
                } catch (Exception exception) {
                    LOGGER.info("error while parsing full address {}", fullAddress, exception);
                    return Optional.empty();
                }
            }
        }

        private Optional<InternetAddress> parseFullAddressUsingMime4J() {
            AddressList addresses = LenientAddressParser.DEFAULT.parseAddressList(fullAddress);

            return addresses.flatten()
                .stream()
                .findFirst()
                .map(Throwing.function(mailbox -> {
                    if (looksLikeBareName(fullAddress, mailbox)) {
                        return new InternetAddress(null, fullAddress, StandardCharsets.UTF_8.name());
                    }

                    String addr = mailbox.getAddress();
                    String name = mailbox.getName();
                    return new InternetAddress(addr, name, StandardCharsets.UTF_8.name());
                }));
        }

        private boolean looksLikeBareName(String value, Mailbox mailbox) {
            return !value.contains("@") && mailbox.getDomain() == null;
        }

        boolean matchesTextIgnoreCase(String text) {
            return fullAddress.equalsIgnoreCase(text)
                || address.filter(text::equalsIgnoreCase).isPresent()
                || personal.filter(text::equalsIgnoreCase).isPresent();
        }

        boolean isAddressWithoutName() {
            return name.isEmpty() && address.filter(value -> value.indexOf('@') > 0).isPresent();
        }

        boolean containsIgnoreCase(String text) {
            return Strings.CI.contains(fullAddress, text);
        }

        /**
         * Only looks in the address of the mailbox when there is one: its name does not tell who it is.
         */
        boolean containsAddressIgnoreCase(String searchedAddress) {
            return address.map(value -> fullAddress.endsWith(">") ? "<" + value + ">" : value)
                .map(value -> Strings.CI.contains(value, searchedAddress))
                .orElseGet(() -> containsIgnoreCase(searchedAddress));
        }

        boolean matchesIgnoreCase(AddressHeader other) {
            boolean sameAddress = OptionalUtils.matches(address, other.address, String::equalsIgnoreCase);
            boolean samePersonal = OptionalUtils.matches(personal, other.personal, String::equalsIgnoreCase);
            boolean personalMatchesAddress = OptionalUtils.matches(personal, other.address, String::equalsIgnoreCase);

            return fullAddress.equalsIgnoreCase(other.fullAddress)
                || (sameAddress && samePersonal)
                || (sameAddress && !personal.isPresent())
                || (samePersonal && !address.isPresent())
                || (personalMatchesAddress && sameAddress);
        }
    }

    class ExactAddressContentMatcher implements ContentMatcher {
        @Override
        public boolean match(Stream<String> contents, String valueToMatch) {
            return contents.map(ContentMatcher::asAddressHeader)
                .anyMatch(asPredicate(valueToMatch));
        }

        private Predicate<AddressHeader> asPredicate(String valueToMatch) {
            // Matching one of the addresses of a group or of a list would not be exact: they are compared as a whole, as names are
            return AddressHelper.readSingleAddressAsString(valueToMatch)
                .<Predicate<AddressHeader>>map(address -> new AddressHeader(address)::matchesIgnoreCase)
                .orElseGet(() -> textPredicate(valueToMatch));
        }

        private Predicate<AddressHeader> textPredicate(String valueToMatch) {
            String text = valueToMatch.trim();
            // As mime4j does for the names that are not quoted
            String collapsedText = StringUtils.normalizeSpace(text);

            return addressHeader -> addressHeader.matchesTextIgnoreCase(text) || addressHeader.matchesTextIgnoreCase(collapsedText);
        }
    }

    class ParsedFlag {
        private final Optional<Keyword> keyword;

        private ParsedFlag(String flag) {
            this.keyword = parseFlag(flag);
        }

        private Optional<Keyword> parseFlag(String maybeFlag) {
            if (maybeFlag == null) {
                return Optional.empty();
            }

            String sanitizedFlag = sanitizeFlag(maybeFlag).trim().toUpperCase();

            Either<String, Keyword> result = Keyword.parse(sanitizedFlag);

            if (result.isRight()) {
                return Optional.of(result.right().get());
            } else {
                return Optional.empty();
            }
        }

        private String sanitizeFlag(String maybeFlag) {
            if (maybeFlag.startsWith("\\") || maybeFlag.startsWith("$")) {
                return maybeFlag.substring(1);
            }
            return maybeFlag;
        }

        boolean matches(ParsedFlag otherFlag) {
            return OptionalUtils.matches(keyword, otherFlag.keyword,
                (k1, k2) -> k1.getFlagName().equals(k2.getFlagName()));
        }
    }

    ContentMatcher STRING_CONTAINS_MATCHER = (contents, valueToMatch) -> contents.anyMatch(content -> Strings.CI.contains(content, valueToMatch));
    ContentMatcher IS_OLDER_THAN_MATCHER = (contents, valueToMatch) -> {
        Duration duration = DurationParser.parse(valueToMatch);
        Instant horizon = Clock.systemUTC().instant().minus(duration);
        return contents
            .map(dateField -> DateTimeFieldLenientImpl.PARSER.parse(new RawField("Date", MimeUtil.unfold(dateField)), DecodeMonitor.SILENT).getDate().toInstant())
            .anyMatch(date -> date.isBefore(horizon));
    };
    ContentMatcher IS_NEWER_THAN_MATCHER = (contents, valueToMatch) -> {
        Duration duration = DurationParser.parse(valueToMatch);
        Instant horizon = Clock.systemUTC().instant().minus(duration);
        return contents
            .map(dateField -> DateTimeFieldLenientImpl.PARSER.parse(new RawField("Date", MimeUtil.unfold(dateField)), DecodeMonitor.SILENT).getDate().toInstant())
            .anyMatch(date -> date.isAfter(horizon));
    };
    ContentMatcher FLAG_IS_SET_MATCHER = (contents, valueToMatch) -> {
        ParsedFlag flagToMatch = new ParsedFlag(valueToMatch);
        return contents
            .map(ParsedFlag::new)
            .anyMatch(flag -> flag.matches(flagToMatch));
    };
    ContentMatcher FLAG_IS_UNSET_MATCHER = (contents, valueToMatch) -> {
        ParsedFlag flagToMatch = new ParsedFlag(valueToMatch);
        return contents
            .map(ParsedFlag::new)
            .noneMatch(flag -> flag.matches(flagToMatch));
    };
    ContentMatcher STRING_NOT_CONTAINS_MATCHER = negate(STRING_CONTAINS_MATCHER);
    ContentMatcher STRING_EXACTLY_EQUALS_MATCHER = (contents, valueToMatch) -> contents.anyMatch(content -> Strings.CI.equals(content, valueToMatch));
    ContentMatcher STRING_NOT_EXACTLY_EQUALS_MATCHER = negate(STRING_EXACTLY_EQUALS_MATCHER);
    ContentMatcher STRING_START_WITH_MATCHER = (contents, valueToMatch) -> contents.anyMatch(content -> Strings.CI.startsWith(content, valueToMatch));
    ContentMatcher ANY_MATCHER = (contents, valueToMatch) -> contents.anyMatch(StringUtils::isNotBlank);

    ContentMatcher ADDRESS_CONTAINS_MATCHER = (contents, valueToMatch) -> contents
        .map(ContentMatcher::asAddressHeader)
        .anyMatch(addressContains(valueToMatch));
    ContentMatcher ADDRESS_NOT_CONTAINS_MATCHER = negate(ADDRESS_CONTAINS_MATCHER);
    ContentMatcher ADDRESS_NOT_EXACTLY_EQUALS_MATCHER = negate(new ExactAddressContentMatcher());
    ContentMatcher ADDRESS_START_WITH_MATCHER = (contents, valueToMatch) -> contents
        .map(ContentMatcher::asAddressHeader)
        .anyMatch(addressHeader -> Strings.CI.startsWith(addressHeader.fullAddress, valueToMatch));

    Map<Rule.Condition.Comparator, ContentMatcher> DATE_MATCHER_REGISTRY = ImmutableMap.<Rule.Condition.Comparator, ContentMatcher>builder()
        .put(Rule.Condition.Comparator.IS_NEWER_THAN, IS_NEWER_THAN_MATCHER)
        .put(Rule.Condition.Comparator.IS_OLDER_THAN, IS_OLDER_THAN_MATCHER)
        .build();

    Map<Rule.Condition.Comparator, ContentMatcher> FLAG_MATCHER_REGISTRY = ImmutableMap.<Rule.Condition.Comparator, ContentMatcher>builder()
        .put(Rule.Condition.Comparator.IS_SET, FLAG_IS_SET_MATCHER)
        .put(Rule.Condition.Comparator.IS_UNSET, FLAG_IS_UNSET_MATCHER)
        .build();

    Map<Rule.Condition.Comparator, ContentMatcher> HEADER_ADDRESS_MATCHER_REGISTRY = ImmutableMap.<Rule.Condition.Comparator, ContentMatcher>builder()
        .put(Rule.Condition.Comparator.CONTAINS, ADDRESS_CONTAINS_MATCHER)
        .put(Rule.Condition.Comparator.NOT_CONTAINS, ADDRESS_NOT_CONTAINS_MATCHER)
        .put(Rule.Condition.Comparator.EXACTLY_EQUALS, new ExactAddressContentMatcher())
        .put(Rule.Condition.Comparator.NOT_EXACTLY_EQUALS, ADDRESS_NOT_EXACTLY_EQUALS_MATCHER)
        .put(Rule.Condition.Comparator.START_WITH, ADDRESS_START_WITH_MATCHER)
        .build();

    Map<Rule.Condition.Comparator, ContentMatcher> CONTENT_STRING_MATCHER_REGISTRY = ImmutableMap.<Rule.Condition.Comparator, ContentMatcher>builder()
        .put(Rule.Condition.Comparator.CONTAINS, STRING_CONTAINS_MATCHER)
        .put(Rule.Condition.Comparator.NOT_CONTAINS, STRING_NOT_CONTAINS_MATCHER)
        .put(Rule.Condition.Comparator.EXACTLY_EQUALS, STRING_EXACTLY_EQUALS_MATCHER)
        .put(Rule.Condition.Comparator.NOT_EXACTLY_EQUALS, STRING_NOT_EXACTLY_EQUALS_MATCHER)
        .put(Rule.Condition.Comparator.START_WITH, STRING_START_WITH_MATCHER)
        .put(Rule.Condition.Comparator.ANY, ANY_MATCHER)
        .build();

    Map<Rule.Condition.Field, Map<Rule.Condition.Comparator, ContentMatcher>> CONTENT_MATCHER_REGISTRY = ImmutableMap.<Rule.Condition.Field, Map<Rule.Condition.Comparator, ContentMatcher>>builder()
        .put(Rule.Condition.FixedField.SUBJECT, CONTENT_STRING_MATCHER_REGISTRY)
        .put(Rule.Condition.FixedField.TO, HEADER_ADDRESS_MATCHER_REGISTRY)
        .put(Rule.Condition.FixedField.CC, HEADER_ADDRESS_MATCHER_REGISTRY)
        .put(Rule.Condition.FixedField.RECIPIENT, HEADER_ADDRESS_MATCHER_REGISTRY)
        .put(Rule.Condition.FixedField.FROM, HEADER_ADDRESS_MATCHER_REGISTRY)
        .put(Rule.Condition.FixedField.SENT_DATE, DATE_MATCHER_REGISTRY)
        .put(Rule.Condition.FixedField.INTERNAL_DATE, DATE_MATCHER_REGISTRY)
        .put(Rule.Condition.FixedField.SAVED_DATE, DATE_MATCHER_REGISTRY)
        .put(Rule.Condition.FixedField.FLAG, FLAG_MATCHER_REGISTRY)
        .build();

    private static Predicate<AddressHeader> addressContains(String valueToMatch) {
        boolean isAddress = AddressHelper.readSingleAddressAsString(valueToMatch)
            // Not the address read: @james.org is written ""@james.org
            .map(any -> new AddressHeader(valueToMatch))
            .filter(AddressHeader::isAddressWithoutName)
            .isPresent();
        if (isAddress) {
            return addressHeader -> addressHeader.containsAddressIgnoreCase(valueToMatch);
        }
        return addressHeader -> addressHeader.containsIgnoreCase(valueToMatch);
    }

    static ContentMatcher negate(ContentMatcher contentMatcher) {
        return (Stream<String> contents, String valueToMatch) ->
            !contentMatcher.match(contents, valueToMatch);
    }

    static Optional<ContentMatcher> asContentMatcher(Rule.Condition.Field field, Rule.Condition.Comparator comparator) {
        return Optional.ofNullable(CONTENT_MATCHER_REGISTRY.get(field))
            .map(matcherRegistry -> matcherRegistry.get(comparator))
            .or(() -> {
                Preconditions.checkArgument(field instanceof Rule.Condition.CustomHeaderField);
                return Optional.of(CONTENT_STRING_MATCHER_REGISTRY.get(comparator));
            });
    }

    static AddressHeader asAddressHeader(String addressAsString) {
        return new AddressHeader(addressAsString);
    }

    boolean match(Stream<String> contents, String valueToMatch);

}
