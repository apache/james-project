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

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.SortedMap;
import java.util.TreeMap;

import jakarta.mail.Flags;

import com.google.common.annotations.VisibleForTesting;

/**
 * Builds the flags applicable to a mailbox: the ones announced by IMAP in the FLAGS and PERMANENTFLAGS responses.
 *
 * At most {@link #MAX_APPLICABLE_USER_FLAGS} user flags are kept, the first ones in alphabetical order. The flags of the messages
 * are not concerned: the user flags left out can still be read, stored and searched. The user flags IMAP can not write are not
 * kept, hence do not count.
 */
public class ApplicableFlagBuilder {
    public static final String MAX_APPLICABLE_USER_FLAGS_PROPERTY = "james.mailbox.max.applicable.user.flags";
    public static final int DEFAULT_MAX_APPLICABLE_USER_FLAGS = 64;
    public static final int MAX_APPLICABLE_USER_FLAGS = evaluateMaxApplicableUserFlags();
    private static final String NON_ATOM_CHARS = "(){%*\"\\]";

    private static int evaluateMaxApplicableUserFlags() {
        int value = Integer.getInteger(MAX_APPLICABLE_USER_FLAGS_PROPERTY, DEFAULT_MAX_APPLICABLE_USER_FLAGS);
        if (value < 0) {
            throw new IllegalArgumentException(MAX_APPLICABLE_USER_FLAGS_PROPERTY + " must be positive, or 0 for no limit, got " + value);
        }
        if (value == 0) {
            return Integer.MAX_VALUE;
        }
        return value;
    }

    @VisibleForTesting static final Flags DEFAULT_APPLICABLE_FLAGS = FlagsBuilder.builder()
            .add(Flags.Flag.ANSWERED,
                    Flags.Flag.DELETED,
                    Flags.Flag.DRAFT,
                    Flags.Flag.FLAGGED,
                    Flags.Flag.SEEN)
            .build();

    public static ApplicableFlagBuilder builder() {
        return new ApplicableFlagBuilder();
    }

    /**
     * @return the given user flags, limited to {@link #MAX_APPLICABLE_USER_FLAGS}. The limit applies before they enter a
     * {@link Flags}, which is slow when many of them share a hash code.
     */
    public static Flags limitUserFlags(Collection<String> userFlags) {
        SortedMap<String, String> sorted = new TreeMap<>();
        userFlags.forEach(userFlag -> sorted.put(caseInsensitive(userFlag), userFlag));
        return addUserFlags(new Flags(), sorted);
    }

    /**
     * @return the key identifying a user flag, whose case does not matter for {@link Flags}
     */
    public static String caseInsensitive(String userFlag) {
        return userFlag.toLowerCase(Locale.ENGLISH);
    }

    /**
     * RFC 9051: a keyword is an atom. A stored user flag that is not one, set by an older version or a mailet,
     * would break the IMAP responses it is written into.
     */
    public static boolean isKeyword(String userFlag) {
        return !userFlag.isEmpty() && userFlag.chars()
            .allMatch(c -> c > 0x20 && c < 0x7F && NON_ATOM_CHARS.indexOf(c) < 0);
    }

    private static Flags addUserFlags(Flags flags, SortedMap<String, String> userFlags) {
        userFlags.values().stream()
            .filter(ApplicableFlagBuilder::isKeyword)
            .limit(MAX_APPLICABLE_USER_FLAGS)
            .forEach(flags::add);
        return flags;
    }

    public static ApplicableFlagBuilder from(Flags... flags) {
        return new ApplicableFlagBuilder()
                .add(flags);
    }

    public static ApplicableFlagBuilder from(String... flags) {
        return new ApplicableFlagBuilder()
                .add(flags);
    }

    private final FlagsBuilder systemFlags;
    private final SortedMap<String, String> userFlags;

    private ApplicableFlagBuilder() {
        systemFlags = FlagsBuilder.builder().add(DEFAULT_APPLICABLE_FLAGS);
        userFlags = new TreeMap<>();
    }

    public ApplicableFlagBuilder add(String... flags) {
        for (String userFlag : flags) {
            userFlags.put(caseInsensitive(userFlag), userFlag);
        }
        return this;
    }

    public ApplicableFlagBuilder add(Flags... flags) {
        return add(Arrays.asList(flags));
    }

    public ApplicableFlagBuilder add(List<Flags> flags) {
        for (Flags flag : flags) {
            systemFlags.add(flag.getSystemFlags());
            add(flag.getUserFlags());
        }
        return this;
    }

    public Flags build() {
        Flags flags = systemFlags.build();
        flags.remove(Flags.Flag.RECENT);
        flags.remove(Flags.Flag.USER);
        return addUserFlags(flags, userFlags);
    }
}
