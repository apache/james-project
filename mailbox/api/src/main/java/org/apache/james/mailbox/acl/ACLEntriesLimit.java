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
package org.apache.james.mailbox.acl;

import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.model.MailboxACL;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;

/**
 * Limits the entries that users can add to the ACL of a mailbox.
 *
 * The protocols check it, for the requests of the users. RightManager does not: the server itself, for instance when a mailbox
 * gets the ACL of its parent, and the administrators are not limited.
 *
 * An ACL above the limit can still be read, and its entries can be changed or removed: only its growth is refused.
 *
 * @param maxEntries {@link #UNLIMITED} for no limit
 */
public record ACLEntriesLimit(int maxEntries) {
    public static final String MAX_ACL_ENTRIES_PROPERTY = "james.mailbox.max.acl.entries";
    public static final int UNLIMITED = -1;
    public static final int DEFAULT_MAX_ACL_ENTRIES = 1000;
    public static final ACLEntriesLimit CONFIGURED = fromSystemProperties();

    @VisibleForTesting
    static ACLEntriesLimit fromSystemProperties() {
        return new ACLEntriesLimit(Integer.getInteger(MAX_ACL_ENTRIES_PROPERTY, DEFAULT_MAX_ACL_ENTRIES));
    }

    public ACLEntriesLimit {
        Preconditions.checkArgument(maxEntries >= UNLIMITED, "%s must be positive, or %s for no limit, got %s",
            MAX_ACL_ENTRIES_PROPERTY, UNLIMITED, maxEntries);
    }

    public boolean isUnlimited() {
        return maxEntries == UNLIMITED;
    }

    public boolean isExceeded(int currentEntries, int updatedEntries) {
        return !isUnlimited()
            && updatedEntries > maxEntries
            && updatedEntries > currentEntries;
    }

    public boolean isExceeded(MailboxACL currentACL, MailboxACL.ACLCommand command) throws UnsupportedRightException {
        return isExceeded(currentACL.getEntries().size(), currentACL.apply(command).getEntries().size());
    }
}
