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

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.Arrays;
import java.util.Comparator;

import jakarta.mail.Flags;

/**
 * {@link MailboxException} raised when an operation would leave a message with more than
 * {@link #MAX_USER_FLAGS_PER_MESSAGE} user flags (IMAP keywords / JMAP keywords), or with user flags
 * whose total size exceeds {@link #MAX_USER_FLAGS_TOTAL_SIZE} bytes.
 *
 * The count limit defaults to {@value #DEFAULT_MAX_USER_FLAGS_PER_MESSAGE} and can be changed with the
 * {@value #MAX_USER_FLAGS_PER_MESSAGE_PROPERTY} system property.
 *
 * The size limit (sum of the UTF-8 lengths of the user flags of a message) defaults to
 * {@value #DEFAULT_MAX_USER_FLAGS_TOTAL_SIZE} bytes and can be changed with the
 * {@value #MAX_USER_FLAGS_TOTAL_SIZE_PROPERTY} system property. It keeps the events describing a single
 * message well below the event bus maximum message size.
 */
public class TooManyUserFlagsException extends MailboxException {
    public static final String MAX_USER_FLAGS_PER_MESSAGE_PROPERTY = "james.mailbox.max.user.flags.per.message";
    public static final int DEFAULT_MAX_USER_FLAGS_PER_MESSAGE = 128;
    public static final int MAX_USER_FLAGS_PER_MESSAGE = strictlyPositiveIntProperty(MAX_USER_FLAGS_PER_MESSAGE_PROPERTY, DEFAULT_MAX_USER_FLAGS_PER_MESSAGE);
    public static final String MAX_USER_FLAGS_TOTAL_SIZE_PROPERTY = "james.mailbox.max.user.flags.total.size";
    public static final int DEFAULT_MAX_USER_FLAGS_TOTAL_SIZE = 4096;
    public static final int MAX_USER_FLAGS_TOTAL_SIZE = strictlyPositiveIntProperty(MAX_USER_FLAGS_TOTAL_SIZE_PROPERTY, DEFAULT_MAX_USER_FLAGS_TOTAL_SIZE);

    private static final long serialVersionUID = 1L;

    /**
     * Validates flags set on a new message (append, import, creation).
     */
    public static void validate(Flags flags) throws TooManyUserFlagsException {
        if (exceedsLimit(flags)) {
            throw of(flags);
        }
    }

    /**
     * Validates a count of user flags, prior to building the corresponding {@link Flags}.
     */
    public static void validateCount(int userFlagsCount) throws TooManyUserFlagsException {
        if (userFlagsCount > MAX_USER_FLAGS_PER_MESSAGE) {
            throw tooMany(userFlagsCount);
        }
    }

    /**
     * Validates a flags update. An update adding no user flag is always accepted, so that a message
     * already above the limit can still have its system flags updated and its user flags removed.
     */
    public static void validate(Flags oldFlags, Flags newFlags) throws TooManyUserFlagsException {
        if (exceedsLimit(oldFlags, newFlags)) {
            throw of(newFlags);
        }
    }

    public static boolean exceedsLimit(Flags flags) {
        return exceedsLimit(flags.getUserFlags());
    }

    public static boolean exceedsLimit(Flags oldFlags, Flags newFlags) {
        String[] newUserFlags = newFlags.getUserFlags();
        return exceedsLimit(newUserFlags)
            && !Arrays.stream(newUserFlags).allMatch(oldFlags::contains);
    }

    /**
     * @return the exception describing which limit the given flags exceed
     */
    public static TooManyUserFlagsException of(Flags flags) {
        String[] userFlags = flags.getUserFlags();
        if (userFlags.length > MAX_USER_FLAGS_PER_MESSAGE) {
            return tooMany(userFlags.length);
        }
        return new TooManyUserFlagsException("The user flags of a message can not exceed " + MAX_USER_FLAGS_TOTAL_SIZE + " bytes (got " + totalSize(userFlags) + ")");
    }

    /**
     * @return the user flags to remove for the given flags to respect the limits, empty when they already do. The smallest
     * user flags are retained first, in order to retain as many of them as possible.
     */
    public static Flags exceedingUserFlags(Flags flags) {
        Flags exceeding = new Flags();
        String[] userFlags = flags.getUserFlags();
        if (!exceedsLimit(userFlags)) {
            return exceeding;
        }
        Arrays.sort(userFlags, Comparator.comparingInt(TooManyUserFlagsException::size)
            .thenComparing(Comparator.naturalOrder()));
        long retainedSize = 0;
        for (int i = 0; i < userFlags.length; i++) {
            retainedSize += size(userFlags[i]);
            if (i >= MAX_USER_FLAGS_PER_MESSAGE || retainedSize > MAX_USER_FLAGS_TOTAL_SIZE) {
                exceeding.add(userFlags[i]);
            }
        }
        return exceeding;
    }

    private static TooManyUserFlagsException tooMany(int userFlagsCount) {
        return new TooManyUserFlagsException("A message can not have more than " + MAX_USER_FLAGS_PER_MESSAGE + " user flags (got " + userFlagsCount + ")");
    }

    private static boolean exceedsLimit(String[] userFlags) {
        return userFlags.length > MAX_USER_FLAGS_PER_MESSAGE
            || totalSize(userFlags) > MAX_USER_FLAGS_TOTAL_SIZE;
    }

    private static long totalSize(String[] userFlags) {
        return Arrays.stream(userFlags)
            .mapToLong(TooManyUserFlagsException::size)
            .sum();
    }

    private static int size(String userFlag) {
        return userFlag.getBytes(UTF_8).length;
    }

    private static int strictlyPositiveIntProperty(String property, int defaultValue) {
        int value = Integer.getInteger(property, defaultValue);
        if (value < 1) {
            throw new IllegalArgumentException(property + " must be strictly positive, got " + value);
        }
        return value;
    }

    private TooManyUserFlagsException(String message) {
        super(message);
    }
}
