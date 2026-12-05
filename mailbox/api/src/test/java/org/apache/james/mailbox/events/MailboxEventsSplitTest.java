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

package org.apache.james.mailbox.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.IntStream;

import jakarta.mail.Flags;

import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.ModSeq;
import org.apache.james.mailbox.events.MailboxEvents.Added;
import org.apache.james.mailbox.events.MailboxEvents.Expunged;
import org.apache.james.mailbox.events.MailboxEvents.FlagsUpdated;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageMetaData;
import org.apache.james.mailbox.model.TestId;
import org.apache.james.mailbox.model.TestMessageId;
import org.apache.james.mailbox.model.ThreadId;
import org.apache.james.mailbox.model.UpdatedFlags;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

class MailboxEventsSplitTest {
    private static final Username BOB = Username.of("bob");
    private static final MailboxPath PATH = MailboxPath.forUser(BOB, "INBOX");
    private static final MailboxSession.SessionId SESSION_ID = MailboxSession.SessionId.of(42);
    private static final TestId MAILBOX_ID = TestId.of(18);
    private static final Event.EventId EVENT_ID = Event.EventId.random();

    private static SortedMap<MessageUid, MessageMetaData> metaData(int count) {
        SortedMap<MessageUid, MessageMetaData> result = new TreeMap<>();
        IntStream.rangeClosed(1, count).forEach(i -> {
            TestMessageId messageId = TestMessageId.of(i);
            result.put(MessageUid.of(i), new MessageMetaData(MessageUid.of(i), ModSeq.of(i), new Flags("keyword"), 12,
                new Date(), Optional.empty(), messageId, ThreadId.fromBaseMessageId(messageId)));
        });
        return result;
    }

    private static List<MessageUid> uids(List<Event> parts, int index) {
        return ImmutableList.copyOf(((MailboxEvents.MessageEvent) parts.get(index)).getUids());
    }

    @Test
    void flagsUpdatedShouldBeSplitIntoTwoEventsOfTheSameMailbox() {
        List<UpdatedFlags> updatedFlags = IntStream.rangeClosed(1, 5)
            .mapToObj(i -> UpdatedFlags.builder()
                .uid(MessageUid.of(i))
                .modSeq(ModSeq.of(i))
                .oldFlags(new Flags())
                .newFlags(new Flags("keyword"))
                .build())
            .collect(ImmutableList.toImmutableList());
        FlagsUpdated event = new FlagsUpdated(SESSION_ID, BOB, PATH, MAILBOX_ID, updatedFlags, EVENT_ID);

        List<Event> parts = event.splitInHalf().orElseThrow();

        assertThat(parts).hasSize(2)
            .allSatisfy(part -> {
                assertThat(part).isInstanceOf(FlagsUpdated.class);
                assertThat(((FlagsUpdated) part).getMailboxId()).isEqualTo(MAILBOX_ID);
                assertThat(((FlagsUpdated) part).getSessionId()).isEqualTo(SESSION_ID);
                assertThat(part.getEventId()).isNotEqualTo(EVENT_ID);
            });
        assertThat(parts.get(0).getEventId()).isNotEqualTo(parts.get(1).getEventId());
        assertThat(((FlagsUpdated) parts.get(0)).getUpdatedFlags()).isEqualTo(updatedFlags.subList(0, 2));
        assertThat(((FlagsUpdated) parts.get(1)).getUpdatedFlags()).isEqualTo(updatedFlags.subList(2, 5));
    }

    @Test
    void addedShouldBeSplitIntoTwoEventsKeepingItsAttributes() {
        Added event = new Added(SESSION_ID, BOB, PATH, MAILBOX_ID, metaData(4), EVENT_ID,
            Added.IS_DELIVERY, !Added.IS_APPENDED, Optional.of(TestId.of(19)));

        List<Event> parts = event.splitInHalf().orElseThrow();

        assertThat(parts).hasSize(2)
            .allSatisfy(part -> {
                Added added = (Added) part;
                assertThat(added.getMailboxId()).isEqualTo(MAILBOX_ID);
                assertThat(added.isDelivery()).isTrue();
                assertThat(added.isAppended()).isFalse();
                assertThat(added.movedFromMailboxId()).contains(TestId.of(19));
            });
        assertThat(uids(parts, 0)).containsExactly(MessageUid.of(1), MessageUid.of(2));
        assertThat(uids(parts, 1)).containsExactly(MessageUid.of(3), MessageUid.of(4));
    }

    @Test
    void expungedShouldBeSplitIntoTwoEventsKeepingItsAttributes() {
        Expunged event = new Expunged(SESSION_ID, BOB, PATH, MAILBOX_ID, metaData(3), EVENT_ID, Optional.of(TestId.of(19)));

        List<Event> parts = event.splitInHalf().orElseThrow();

        assertThat(parts).hasSize(2)
            .allSatisfy(part -> assertThat(((Expunged) part).movedToMailboxId()).contains(TestId.of(19)));
        assertThat(uids(parts, 0)).containsExactly(MessageUid.of(1));
        assertThat(uids(parts, 1)).containsExactly(MessageUid.of(2), MessageUid.of(3));
    }

    @Test
    void singleMessageEventsShouldNotBeSplit() {
        assertThat(new Expunged(SESSION_ID, BOB, PATH, MAILBOX_ID, metaData(1), EVENT_ID, Optional.empty()).splitInHalf())
            .isEmpty();
    }
}
