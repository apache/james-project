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

import java.util.Arrays;

import jakarta.mail.Flags;

/**
 * {@link MailboxException} raised when an operation would leave a message with more than
 * {@link #MAX_USER_FLAGS_PER_MESSAGE} user flags (IMAP keywords / JMAP keywords).
 *
 * The limit defaults to {@value #DEFAULT_MAX_USER_FLAGS_PER_MESSAGE} and can be changed with the
 * {@value #MAX_USER_FLAGS_PER_MESSAGE_PROPERTY} system property.
 */
public class TooManyUserFlagsException extends MailboxException {
    public static final String MAX_USER_FLAGS_PER_MESSAGE_PROPERTY = "james.mailbox.max.user.flags.per.message";
    public static final int DEFAULT_MAX_USER_FLAGS_PER_MESSAGE = 128;
    public static final int MAX_USER_FLAGS_PER_MESSAGE = maxUserFlagsPerMessage();

    private static final long serialVersionUID = 1L;

    /**
     * Validates flags set on a new message (append, import, creation).
     */
    public static void validate(Flags flags) throws TooManyUserFlagsException {
        if (exceedsLimit(flags)) {
            throw new TooManyUserFlagsException(flags.getUserFlags().length);
        }
    }

    /**
     * Validates a flags update. An update adding no user flag is always accepted, so that a message
     * already above the limit can still have its system flags updated and its user flags removed.
     */
    public static void validate(Flags oldFlags, Flags newFlags) throws TooManyUserFlagsException {
        if (exceedsLimit(oldFlags, newFlags)) {
            throw new TooManyUserFlagsException(newFlags.getUserFlags().length);
        }
    }

    public static boolean exceedsLimit(Flags flags) {
        return flags.getUserFlags().length > MAX_USER_FLAGS_PER_MESSAGE;
    }

    public static boolean exceedsLimit(Flags oldFlags, Flags newFlags) {
        String[] newUserFlags = newFlags.getUserFlags();
        return newUserFlags.length > MAX_USER_FLAGS_PER_MESSAGE
            && !Arrays.stream(newUserFlags).allMatch(oldFlags::contains);
    }

    private static int maxUserFlagsPerMessage() {
        int value = Integer.getInteger(MAX_USER_FLAGS_PER_MESSAGE_PROPERTY, DEFAULT_MAX_USER_FLAGS_PER_MESSAGE);
        if (value < 1) {
            throw new IllegalArgumentException(MAX_USER_FLAGS_PER_MESSAGE_PROPERTY + " must be strictly positive, got " + value);
        }
        return value;
    }

    public TooManyUserFlagsException(int userFlagCount) {
        super("A message can not have more than " + MAX_USER_FLAGS_PER_MESSAGE + " user flags (got " + userFlagCount + ")");
    }
}
