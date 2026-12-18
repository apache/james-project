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

package org.apache.james.event.json;

import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.apache.james.event.json.EventFieldFixture.COUNT_QUOTA;
import static org.apache.james.event.json.EventFieldFixture.MAILBOX_ADDED;
import static org.apache.james.event.json.EventFieldFixture.META_DATA;
import static org.apache.james.event.json.EventFieldFixture.META_DATA_POINTER;
import static org.apache.james.event.json.EventFieldFixture.QUOTA_ROOT;
import static org.apache.james.event.json.EventFieldFixture.SIZE_QUOTA;
import static org.apache.james.event.json.EventFieldFixture.added;
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.EventFieldFixture.quotaUsageUpdated;
import static org.apache.james.event.json.EventFieldFixture.readMetaData;
import static org.apache.james.event.json.SerializerFixture.EVENT_SERIALIZER;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;

import org.apache.james.core.Username;
import org.apache.james.core.quota.QuotaCountUsage;
import org.apache.james.events.Event;
import org.apache.james.events.SerializationResult;
import org.apache.james.mailbox.ModSeq;
import org.apache.james.mailbox.events.MailboxEvents.Added;
import org.apache.james.mailbox.events.MailboxEvents.MailboxAdded;
import org.apache.james.mailbox.events.MailboxEvents.QuotaUsageUpdatedEvent;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.TestMessageId;
import org.apache.james.mailbox.model.ThreadId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;

/**
 * Events are exchanged between nodes running different versions, and stored in dead letters: what used to be readable has to remain so.
 */
class EventFormatCompatibilityTest {
    private static final Event QUOTA_UPDATED = quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA);

    @ParameterizedTest
    @CsvSource({
        "2018-12-14T09:41:51.541Z, 2018-12-14T09:41:51.541Z",
        "2018-12-14T09:41:51.5Z, 2018-12-14T09:41:51.500Z",
        "2018-12-14T09:41:51Z, 2018-12-14T09:41:51Z",
        "2018-12-14T09:41Z, 2018-12-14T09:41:00Z",
        "2018-12-14t09:41:51z, 2018-12-14T09:41:51Z",
        "2018-12-14T09:41:51+07:00, 2018-12-14T02:41:51Z",
        "2018-12-14T09:41:51+01:00[Europe/Paris], 2018-12-14T08:41:51Z"})
    void datesShouldBeReadWhateverTheirOffsetAndPrecision(String date, Instant expected) {
        assertThat(readMetaData(META_DATA_POINTER + "/internalDate", "\"" + date + "\"").getInternalDate())
            .isEqualTo(Date.from(expected));
    }

    @Test
    void timestampsShouldBeReadAsDates() {
        assertThat(readMetaData(META_DATA_POINTER + "/internalDate", "1544780511541").getInternalDate())
            .isEqualTo(Date.from(Instant.parse("2018-12-14T09:41:51.541Z")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2018-02-30T09:41:51Z", "2018-12-14T24:00:00Z", "2018-12-14T09:41:51", "2018-12-14T09:41:51.541Z "})
    void invalidDatesShouldNotBeRead(String date) {
        assertThat(deserializeWithField(added(META_DATA), META_DATA_POINTER + "/internalDate", "\"" + date + "\"").isSuccess())
            .isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"35.0", "3.5e1", "350e-1"})
    void integersShouldBeReadWhateverTheirNotation(String modSeq) {
        assertThat(readMetaData(META_DATA_POINTER + "/modSeq", modSeq).getModSeq())
            .isEqualTo(ModSeq.of(35));
    }

    @Test
    void quotaFractionsShouldBeTruncated() {
        QuotaUsageUpdatedEvent event = (QuotaUsageUpdatedEvent) deserializeWithField(QUOTA_UPDATED, "/QuotaUsageUpdatedEvent/countQuota/used", "12.9").event();

        assertThat(event.getCountQuota().getUsed())
            .isEqualTo(QuotaCountUsage.count(12));
    }

    @ParameterizedTest
    @ValueSource(strings = {"9223372036854775808", "-9223372036854775809", "1e30"})
    void quotasNotFittingInALongShouldNotBeRead(String used) {
        assertThat(deserializeWithField(QUOTA_UPDATED, "/QuotaUsageUpdatedEvent/sizeQuota/used", used).isSuccess())
            .isFalse();
    }

    @Test
    void absentQuotaLimitShouldNotBeReadAsUnlimited() {
        assertThat(deserializeWithField(QUOTA_UPDATED, "/QuotaUsageUpdatedEvent/countQuota", "{\"used\":12,\"limits\":{}}").isSuccess())
            .isFalse();
    }

    @Test
    void nullOptionalFieldsShouldBeReadAsAbsent() {
        assertThat(readMetaData(META_DATA_POINTER + "/threadId", "null").getThreadId())
            .isEqualTo(ThreadId.fromBaseMessageId(TestMessageId.of(42)));
        assertThat(readMetaData(META_DATA_POINTER + "/saveDate", "null").getSaveDate())
            .isEmpty();

        Added added = (Added) deserializeWithField(added(META_DATA), "/Added/isDelivery", "null").event();
        assertThat(added.isDelivery()).isFalse();
        added = (Added) deserializeWithField(added(META_DATA), "/Added/isAppended", "null").event();
        assertThat(added.isAppended()).isTrue();
    }

    @Test
    void optionalFieldsOfAnotherTypeShouldNotBeRead() {
        assertThat(deserializeWithField(added(META_DATA), "/Added/isDelivery", "\"true\"").isSuccess())
            .isFalse();
    }

    @Test
    void unknownFieldsShouldBeIgnored() {
        assertThat(deserializeWithField(MAILBOX_ADDED, "/MailboxAdded/fromTheFuture", "{\"a\":[1]}").event())
            .isEqualTo(MAILBOX_ADDED);
    }

    @Test
    void asEventsShouldReadASingleEvent() {
        String json = EVENT_SERIALIZER.toJson(MAILBOX_ADDED).json();

        assertThat(EVENT_SERIALIZER.asEvents(json).events()).containsExactly(MAILBOX_ADDED);
        assertThat(EVENT_SERIALIZER.asEventsFromBytes(json.getBytes(StandardCharsets.UTF_8)).events()).containsExactly(MAILBOX_ADDED);
    }

    @Test
    void asEventShouldNotReadAList() {
        String json = EVENT_SERIALIZER.toJson(ImmutableList.of(MAILBOX_ADDED)).json();

        assertThat(EVENT_SERIALIZER.asEvent(json).isSuccess()).isFalse();
        assertThat(EVENT_SERIALIZER.fromBytes(json.getBytes(StandardCharsets.UTF_8)).isSuccess()).isFalse();
    }

    @Test
    void bytesShouldHoldTheSameJsonAsStrings() {
        Username username = Username.of("ben");
        MailboxAdded event = new MailboxAdded(MAILBOX_ADDED.getSessionId(), username, MailboxPath.forUser(username, "Envoyés 😀 \"\\"), MAILBOX_ADDED.getMailboxId(), MAILBOX_ADDED.getEventId());
        byte[] bytes = EVENT_SERIALIZER.toJsonBytes(event).jsonBytes();
        byte[] listBytes = EVENT_SERIALIZER.toJsonBytes(ImmutableList.of(event, MAILBOX_ADDED)).jsonBytes();

        assertThatJson(new String(bytes, StandardCharsets.UTF_8)).isEqualTo(EVENT_SERIALIZER.toJson(event).json());
        assertThat(EVENT_SERIALIZER.fromBytes(bytes).event()).isEqualTo(event);
        assertThat(EVENT_SERIALIZER.asEventsFromBytes(listBytes).events()).containsExactly(event, MAILBOX_ADDED);
    }

    @Test
    void unsupportedEventsShouldGiveAFailure() {
        Event unsupported = new Event() {
            @Override
            public EventId getEventId() {
                return SerializerFixture.EVENT_ID;
            }

            @Override
            public Username getUsername() {
                return Username.of("bob");
            }

            @Override
            public boolean isNoop() {
                return false;
            }
        };

        assertThat(EVENT_SERIALIZER.toJson(unsupported)).isInstanceOf(SerializationResult.Failure.class);
        assertThat(EVENT_SERIALIZER.toJsonBytes(unsupported)).isInstanceOf(SerializationResult.Failure.class);
    }
}
