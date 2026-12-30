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
package org.apache.james.mailbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MailboxCountLimitTest {
    private static final MailboxCountLimit DEFAULT = new MailboxCountLimit(16000);

    @AfterEach
    void tearDown() {
        System.clearProperty(MailboxCountLimit.MAX_MAILBOXES_PER_USER_PROPERTY);
    }

    @Test
    void shouldDefaultTo16000() {
        assertThat(MailboxCountLimit.fromSystemProperties()).isEqualTo(DEFAULT);
    }

    @Test
    void shouldBeConfigurable() {
        System.setProperty(MailboxCountLimit.MAX_MAILBOXES_PER_USER_PROPERTY, "12");

        assertThat(MailboxCountLimit.fromSystemProperties()).isEqualTo(new MailboxCountLimit(12));
    }

    @Test
    void shouldNotLimitWhenMinusOne() {
        System.setProperty(MailboxCountLimit.MAX_MAILBOXES_PER_USER_PROPERTY, "-1");

        assertThat(MailboxCountLimit.fromSystemProperties().isUnlimited()).isTrue();
    }

    @Test
    void shouldRejectOtherNegativeValues() {
        System.setProperty(MailboxCountLimit.MAX_MAILBOXES_PER_USER_PROPERTY, "-2");

        assertThatThrownBy(MailboxCountLimit::fromSystemProperties)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(MailboxCountLimit.MAX_MAILBOXES_PER_USER_PROPERTY)
            .hasMessageContaining("-2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "many", "0x10", "99999999999"})
    void shouldRejectValuesThatAreNotIntegers(String value) {
        System.setProperty(MailboxCountLimit.MAX_MAILBOXES_PER_USER_PROPERTY, value);

        assertThatThrownBy(MailboxCountLimit::fromSystemProperties)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(MailboxCountLimit.MAX_MAILBOXES_PER_USER_PROPERTY)
            .hasMessageContaining("'" + value + "'");
    }
}
