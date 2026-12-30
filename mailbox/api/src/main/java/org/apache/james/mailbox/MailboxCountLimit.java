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

import java.util.Optional;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;

/**
 * Limits the mailboxes that the requests of the users can give to an account. The server itself and the administrators
 * are not limited.
 *
 * An account above the limit keeps its mailboxes, which can still be renamed or deleted: only its growth is refused.
 *
 * @param maxMailboxes {@link #UNLIMITED} for no limit, 0 for users to create their INBOX only
 */
public record MailboxCountLimit(int maxMailboxes) {
    /** The system property setting the limit, see jvm.properties */
    public static final String MAX_MAILBOXES_PER_USER_PROPERTY = "james.mailbox.max.mailboxes.per.user";
    /** Value of the property for no limit */
    public static final int UNLIMITED = -1;
    /** The limit when the property is not set */
    public static final int DEFAULT_MAX_MAILBOXES_PER_USER = 16000;
    /** The limit read from the property once, when James starts */
    public static final MailboxCountLimit CONFIGURED = fromSystemProperties();

    @VisibleForTesting
    static MailboxCountLimit fromSystemProperties() {
        return Optional.ofNullable(System.getProperty(MAX_MAILBOXES_PER_USER_PROPERTY))
            .map(value -> new MailboxCountLimit(parse(value)))
            .orElse(new MailboxCountLimit(DEFAULT_MAX_MAILBOXES_PER_USER));
    }

    private static int parse(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(MAX_MAILBOXES_PER_USER_PROPERTY + " must be an integer, got '" + value + "'", e);
        }
    }

    public MailboxCountLimit {
        Preconditions.checkArgument(maxMailboxes >= UNLIMITED, "%s must be zero or more, or %s for no limit, got %s",
            MAX_MAILBOXES_PER_USER_PROPERTY, UNLIMITED, maxMailboxes);
    }

    /**
     * @return true when users can have as many mailboxes as they want
     */
    public boolean isUnlimited() {
        return maxMailboxes == UNLIMITED;
    }
}
