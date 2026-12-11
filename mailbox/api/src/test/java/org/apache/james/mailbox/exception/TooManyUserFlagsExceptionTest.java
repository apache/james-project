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

package org.apache.james.mailbox.exception;

import static org.apache.james.mailbox.exception.TooManyUserFlagsException.MAX_USER_FLAGS_PER_MESSAGE;
import static org.apache.james.mailbox.exception.TooManyUserFlagsException.MAX_USER_FLAGS_TOTAL_SIZE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.mail.Flags;

import org.junit.jupiter.api.Test;

import com.google.common.base.Strings;

class TooManyUserFlagsExceptionTest {
    private static Flags userFlags(String... userFlags) {
        Flags flags = new Flags();
        for (String userFlag : userFlags) {
            flags.add(userFlag);
        }
        return flags;
    }

    private static String keyword(char c, int length) {
        return Strings.repeat(String.valueOf(c), length);
    }

    @Test
    void validateShouldAcceptUserFlagsOfTheMaximumTotalSize() {
        Flags flags = userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE / 2), keyword('b', MAX_USER_FLAGS_TOTAL_SIZE / 2));

        assertThatCode(() -> TooManyUserFlagsException.validate(flags))
            .doesNotThrowAnyException();
    }

    @Test
    void validateShouldRejectUserFlagsExceedingTheMaximumTotalSize() {
        Flags flags = userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE / 2), keyword('b', MAX_USER_FLAGS_TOTAL_SIZE / 2 + 1));

        assertThatThrownBy(() -> TooManyUserFlagsException.validate(flags))
            .isInstanceOf(TooManyUserFlagsException.class)
            .hasMessage("The user flags of a message can not exceed " + MAX_USER_FLAGS_TOTAL_SIZE + " bytes (got " + (MAX_USER_FLAGS_TOTAL_SIZE + 1) + ")");
    }

    @Test
    void validateShouldRejectASingleTooLargeUserFlag() {
        Flags flags = userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE + 1));

        assertThatThrownBy(() -> TooManyUserFlagsException.validate(flags))
            .isInstanceOf(TooManyUserFlagsException.class);
    }

    @Test
    void validateShouldCountBytesRatherThanCharacters() {
        Flags flags = userFlags(keyword('é', MAX_USER_FLAGS_TOTAL_SIZE / 2 + 1));

        assertThatThrownBy(() -> TooManyUserFlagsException.validate(flags))
            .isInstanceOf(TooManyUserFlagsException.class);
    }

    @Test
    void validateShouldStillRejectTooManyUserFlags() {
        String[] keywords = new String[MAX_USER_FLAGS_PER_MESSAGE + 1];
        for (int i = 0; i < keywords.length; i++) {
            keywords[i] = "k" + i;
        }

        assertThatThrownBy(() -> TooManyUserFlagsException.validate(userFlags(keywords)))
            .isInstanceOf(TooManyUserFlagsException.class)
            .hasMessage("A message can not have more than " + MAX_USER_FLAGS_PER_MESSAGE + " user flags (got " + (MAX_USER_FLAGS_PER_MESSAGE + 1) + ")");
    }

    @Test
    void validateUpdateShouldRejectAddingAUserFlagBeyondTheMaximumTotalSize() {
        Flags oldFlags = userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE));
        Flags newFlags = userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE), "b");

        assertThatThrownBy(() -> TooManyUserFlagsException.validate(oldFlags, newFlags))
            .isInstanceOf(TooManyUserFlagsException.class);
    }

    @Test
    void validateUpdateShouldAcceptUpdatesAddingNoUserFlagToAMessageAboveTheMaximumTotalSize() {
        Flags oldFlags = userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE), "b");
        Flags newFlags = userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE), "b");
        newFlags.add(Flags.Flag.SEEN);

        assertThat(TooManyUserFlagsException.exceedsLimit(oldFlags, newFlags)).isFalse();
    }

    @Test
    void exceedingUserFlagsShouldBeEmptyWhenWithinTheLimits() {
        Flags flags = userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE - 1), "b");

        assertThat(TooManyUserFlagsException.exceedingUserFlags(flags)).isEqualTo(new Flags());
    }

    @Test
    void exceedingUserFlagsShouldRetainTheSmallestUserFlags() {
        Flags flags = userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE), "b", "c");
        flags.add(Flags.Flag.SEEN);

        assertThat(TooManyUserFlagsException.exceedingUserFlags(flags))
            .isEqualTo(userFlags(keyword('a', MAX_USER_FLAGS_TOTAL_SIZE)));
    }

    @Test
    void exceedingUserFlagsShouldReturnUserFlagsBeyondTheMaximumCount() {
        Flags flags = new Flags();
        for (int i = 0; i < MAX_USER_FLAGS_PER_MESSAGE + 2; i++) {
            flags.add("k" + i);
        }

        assertThat(TooManyUserFlagsException.exceedingUserFlags(flags).getUserFlags()).hasSize(2);
    }
}
