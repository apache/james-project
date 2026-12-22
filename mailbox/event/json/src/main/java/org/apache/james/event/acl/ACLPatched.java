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
package org.apache.james.event.acl;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.apache.james.event.MailboxAggregateId;
import org.apache.james.eventsourcing.AggregateId;
import org.apache.james.eventsourcing.Event;
import org.apache.james.eventsourcing.EventId;
import org.apache.james.mailbox.acl.ACLDiff;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;

/**
 * The entries of a mailbox ACL changed by an update: unlike {@link ACLUpdated}, it does not hold the whole ACL, which
 * is replayed from the history at each update of the ACL.
 */
public class ACLPatched implements Event {
    public static ACLPatched of(MailboxAggregateId id, EventId eventId, ACLDiff diff, MailboxACL.EntryKey key) {
        return new ACLPatched(id, eventId, new ACLDiff(restrict(diff.getOldACL(), key), restrict(diff.getNewACL(), key)), Optional.of(diff));
    }

    private static MailboxACL restrict(MailboxACL acl, MailboxACL.EntryKey key) {
        return Optional.ofNullable(acl.getEntries().get(key))
            .map(rights -> new MailboxACL(Map.of(key, rights)))
            .orElse(MailboxACL.EMPTY);
    }

    private final MailboxAggregateId id;
    private final EventId eventId;
    private final ACLDiff patch;
    // The diff of the whole ACL, known when the event is generated only: not stored
    private final Optional<ACLDiff> fullDiff;

    public ACLPatched(MailboxAggregateId id, EventId eventId, ACLDiff patch) {
        this(id, eventId, patch, Optional.empty());
    }

    private ACLPatched(MailboxAggregateId id, EventId eventId, ACLDiff patch, Optional<ACLDiff> fullDiff) {
        this.id = id;
        this.eventId = eventId;
        this.patch = patch;
        this.fullDiff = fullDiff;
    }

    public MailboxId mailboxId() {
        return id.asMailboxId();
    }

    @Override
    public EventId eventId() {
        return eventId;
    }

    @Override
    public AggregateId getAggregateId() {
        return id;
    }

    /**
     * @return the diff of the patched entries only
     */
    public ACLDiff getPatch() {
        return patch;
    }

    /**
     * @return the diff of the whole ACL, for the event just generated
     */
    public Optional<ACLDiff> getFullDiff() {
        return fullDiff;
    }

    public MailboxACL applyTo(MailboxACL acl) {
        Map<MailboxACL.EntryKey, MailboxACL.Rfc4314Rights> entries = new HashMap<>(acl.getEntries());
        patch.getOldACL().getEntries().keySet().forEach(entries::remove);
        entries.putAll(patch.getNewACL().getEntries());
        return new MailboxACL(entries);
    }

    @Override
    public final boolean equals(Object o) {
        if (o instanceof ACLPatched) {
            ACLPatched that = (ACLPatched) o;
            return Objects.equals(this.eventId, that.eventId)
                && Objects.equals(this.id, that.id)
                && Objects.equals(this.patch, that.patch);
        }
        return false;
    }

    @Override
    public final int hashCode() {
        return Objects.hash(eventId, id, patch);
    }
}
