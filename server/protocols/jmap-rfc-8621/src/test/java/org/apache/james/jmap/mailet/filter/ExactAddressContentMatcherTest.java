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

import org.apache.james.jmap.mailet.filter.ContentMatcher.ExactAddressContentMatcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ExactAddressContentMatcherTest {
    private static boolean matches(String header, String valueToMatch) {
        return new ExactAddressContentMatcher()
            .match(HeaderExtractor.toAddressContents(new String[] {header}), valueToMatch);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"boss@james.org>, <x\"@evil.com",
        "Boss <\"boss@james.org>, <x\"@evil.com>",
        "\"boss@james.org> x\"@evil.com",
        "\"boss@james.org (\"@evil.com",
        "\"boss@james.org, x\"@evil.com",
        "\"boss@james.org\"@evil.com",
        "\"boss@james.org>, <x\" <x@evil.com>",
        "\"x\\\" <boss@james.org>, \\\"\" <x@evil.com>",
        "=?UTF-8?Q?boss=40james.org=3E,_=3Cx?= <x@evil.com>",
        "=?UTF-8?B?PGJvc3NAamFtZXMub3JnPiwgPHg=?= <x@evil.com>",
        "x@[evil.com>, <boss@james.org]",
        "x@[boss@james.org]",
        "\"boss@james.org ",
        "\"<boss@james.org>"})
    void anotherAddressShouldNotMatch(String header) {
        assertThat(matches(header, "boss@james.org")).isFalse();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "bob@james.org                           | Team: bob@james.org, jane@james.org;",
        "bob@james.org                           | Team: bob@james.org;",
        "EMEA <bob@james.org>                    | Support: EMEA",
        "Jane Doe <bob@james.org>                | Jane Doe (Sales)",
        "bob@james.org                           | bob@james.org, jane@james.org",
        "jane@james.org                          | bob@james.org, jane@james.org",
        "bob@james.org                           | ``",
        "bob@james.org                           | undisclosed-recipients:;",
        "Dupré <bob@james.org>                   | Dupré, René"})
    void valueThatIsNotASingleAddressShouldNotMatchOneOfItsAddresses(String header, String value) {
        assertThat(matches(header, value)).isFalse();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "Bob Smith <bob@james.org>          | `Bob Smith `",
        "Bob Smith <bob@james.org>          | ` Bob Smith`",
        "Bob  Smith <bob@james.org>         | `Bob  Smith`",
        "Bob  Smith <bob@james.org>         | `Bob Smith`",
        "`\"Bob  Smith\" <bob@james.org>`   | `Bob  Smith`"})
    void spacesOfTheValueShouldBeReadAsTheOnesOfTheNames(String header, String value) {
        assertThat(matches(header, value)).isTrue();
    }

    @Test
    void nameHoldingSpecialCharactersShouldMatch() {
        assertThat(matches("\"Jane Doe (Sales)\" <jane@james.org>", "Jane Doe (Sales)")).isTrue();
        assertThat(matches("\"Support: EMEA\" <support@james.org>", "Support: EMEA")).isTrue();
        assertThat(matches("=?UTF-8?Q?Dupr=C3=A9=2C_Ren=C3=A9?= <bob@james.org>", "dupré, rené")).isTrue();
        assertThat(matches("\"Doe, Bob\" <bob@james.org>", "Doe, Bob")).isTrue();
    }
}
