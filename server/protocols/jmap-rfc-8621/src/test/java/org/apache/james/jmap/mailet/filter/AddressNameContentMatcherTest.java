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

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.jmap.api.filtering.Rule.Condition.Comparator;
import org.apache.james.jmap.api.filtering.Rule.Condition.FixedField;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class AddressNameContentMatcherTest {
    private static boolean matches(String header, Comparator comparator, String valueToMatch) {
        return ContentMatcher.asContentMatcher(FixedField.FROM, comparator)
            .get()
            .match(HeaderExtractor.toAddressContents(new String[] {header}), valueToMatch);
    }

    private static void assertMatches(String header, Comparator comparator, Comparator negatedComparator, String valueToMatch, boolean expected) {
        assertThat(matches(header, comparator, valueToMatch)).isEqualTo(expected);
        assertThat(matches(header, negatedComparator, valueToMatch)).isEqualTo(!expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"boss@james.org\" <x@evil.com>",
        "\"BOSS@James.org\" <x@evil.com>",
        "\" boss@james.org \" <x@evil.com>",
        "\"<boss@james.org>\" <x@evil.com>",
        "\"'boss@james.org'\" <x@evil.com>",
        "=?UTF-8?Q?boss=40james.org?= <x@evil.com>",
        "=?UTF-8?B?Ym9zc0BqYW1lcy5vcmc=?= <x@evil.com>",
        "=?UTF-8?Q?=3D=3FUTF-8=3FB=3Fboss=40james.org=3F=3D?= <x@evil.com>",
        "=?UTF-8?Q?=3D=3FUTF-8=3FQ=3Fboss=3D40james.org=3F=3D?= <x@evil.com>",
        "\"The Boss boss@james.org\" <x@evil.com>",
        "\"boss@james.org via a list\" <x@evil.com>",
        "=?UTF-8?Q?The_Boss_=28boss=40james.org=29?= <x@evil.com>"})
    void nameShouldNotMatchAnAddress(String header) {
        assertMatches(header, Comparator.EXACTLY_EQUALS, Comparator.NOT_EXACTLY_EQUALS, "boss@james.org", false);
        assertMatches(header, Comparator.CONTAINS, Comparator.NOT_CONTAINS, "boss@james.org", false);
        assertMatches(header, Comparator.CONTAINS, Comparator.NOT_CONTAINS, "<boss@james.org>", false);
        assertThat(matches(header, Comparator.START_WITH, "boss@james.org")).isFalse();

        assertMatches(header, Comparator.EXACTLY_EQUALS, Comparator.NOT_EXACTLY_EQUALS, "x@evil.com", true);
        assertMatches(header, Comparator.CONTAINS, Comparator.NOT_CONTAINS, "x@evil.com", true);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`\"boss@james.org\" <boss@james.org>`  | boss@james.org",
        "`\"boss@james.org\" <BOSS@james.org>`  | boss@james.org",
        "Boss <boss@james.org>                  | boss@james.org",
        "Boss <boss@james.org>                  | <boss@james.org>",
        "boss@james.org                         | boss@james.org"})
    void addressShouldMatch(String header, String address) {
        assertMatches(header, Comparator.EXACTLY_EQUALS, Comparator.NOT_EXACTLY_EQUALS, address, true);
        assertMatches(header, Comparator.CONTAINS, Comparator.NOT_CONTAINS, address, true);
    }

    @Test
    void containsShouldMatchALongerAddressWhateverItsName() {
        assertMatches("\"boss@james.org\" <big.boss@james.org>", Comparator.CONTAINS, Comparator.NOT_CONTAINS, "boss@james.org", true);
        assertMatches("\"Boss\" <big.boss@james.org>", Comparator.CONTAINS, Comparator.NOT_CONTAINS, "boss@james.org", true);
    }

    @Test
    void valueHoldingANameAndAnAddressShouldCompareBoth() {
        assertMatches("\"boss@james.org\" <x@evil.com>", Comparator.EXACTLY_EQUALS, Comparator.NOT_EXACTLY_EQUALS, "\"boss@james.org\" <boss@james.org>", false);
        assertMatches("\"boss@james.org\" <boss@james.org>", Comparator.EXACTLY_EQUALS, Comparator.NOT_EXACTLY_EQUALS, "\"boss@james.org\" <boss@james.org>", true);
        assertMatches("boss@james.org", Comparator.EXACTLY_EQUALS, Comparator.NOT_EXACTLY_EQUALS, "\"boss@james.org\" <boss@james.org>", true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"The Boss", "Boss", "@james.org", "james.org"})
    void namesShouldStillContainTheValuesThatAreNotAnAddress(String value) {
        assertMatches("\"The Boss @james.org\" <x@evil.com>", Comparator.CONTAINS, Comparator.NOT_CONTAINS, value, true);
    }

    @Test
    void namesShouldStillMatchExactly() {
        assertMatches("\"The Boss\" <x@evil.com>", Comparator.EXACTLY_EQUALS, Comparator.NOT_EXACTLY_EQUALS, "the boss", true);
        assertThat(matches("The Boss <x@evil.com>", Comparator.START_WITH, "The B")).isTrue();
    }
}
