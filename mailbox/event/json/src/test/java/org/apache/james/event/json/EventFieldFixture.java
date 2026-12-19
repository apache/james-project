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

import static org.apache.james.event.json.SerializerFixture.EVENT_ID;
import static org.apache.james.event.json.SerializerFixture.EVENT_SERIALIZER;

import java.time.Instant;
import java.util.Date;
import java.util.Optional;

import jakarta.mail.Flags;

import org.apache.james.core.Username;
import org.apache.james.core.quota.QuotaCountLimit;
import org.apache.james.core.quota.QuotaCountUsage;
import org.apache.james.core.quota.QuotaSizeLimit;
import org.apache.james.core.quota.QuotaSizeUsage;
import org.apache.james.events.DeserializationResult;
import org.apache.james.events.Event;
import org.apache.james.mailbox.MailboxSession.SessionId;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.ModSeq;
import org.apache.james.mailbox.events.MailboxEvents.Added;
import org.apache.james.mailbox.events.MailboxEvents.MailboxAdded;
import org.apache.james.mailbox.events.MailboxEvents.QuotaUsageUpdatedEvent;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageMetaData;
import org.apache.james.mailbox.model.Quota;
import org.apache.james.mailbox.model.QuotaRoot;
import org.apache.james.mailbox.model.TestId;
import org.apache.james.mailbox.model.TestMessageId;
import org.apache.james.mailbox.model.ThreadId;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.util.RawValue;
import com.google.common.collect.ImmutableSortedMap;

/**
 * Exercises a single field of the JSON format, designated by its JSON pointer, through the events holding it.
 */
public interface EventFieldFixture {
    ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    SessionId SESSION_ID = SessionId.of(42);
    Username USERNAME = Username.of("user");
    MailboxPath MAILBOX_PATH = MailboxPath.inbox(USERNAME);
    TestId MAILBOX_ID = TestId.of(18);
    QuotaRoot QUOTA_ROOT = QuotaRoot.quotaRoot("#private&user", Optional.empty());

    MailboxAdded MAILBOX_ADDED = new MailboxAdded(SESSION_ID, USERNAME, MAILBOX_PATH, MAILBOX_ID, EVENT_ID);

    MessageMetaData META_DATA = metaData(MessageUid.of(123456), ModSeq.of(35), new Flags(), TestMessageId.of(42));
    String META_DATA_POINTER = "/Added/added/123456";

    Quota<QuotaCountLimit, QuotaCountUsage> COUNT_QUOTA = Quota.<QuotaCountLimit, QuotaCountUsage>builder()
        .used(QuotaCountUsage.count(12))
        .computedLimit(QuotaCountLimit.count(100))
        .build();
    Quota<QuotaSizeLimit, QuotaSizeUsage> SIZE_QUOTA = Quota.<QuotaSizeLimit, QuotaSizeUsage>builder()
        .used(QuotaSizeUsage.size(1234))
        .computedLimit(QuotaSizeLimit.size(10000))
        .build();

    static MessageMetaData metaData(MessageUid uid, ModSeq modSeq, Flags flags, TestMessageId messageId) {
        return new MessageMetaData(uid, modSeq, flags, 45, Date.from(Instant.parse("2018-12-14T09:41:51.541Z")), Optional.empty(), messageId, ThreadId.fromBaseMessageId(messageId));
    }

    static Added added(MessageMetaData metaData) {
        return new Added(SESSION_ID, USERNAME, MAILBOX_PATH, MAILBOX_ID, ImmutableSortedMap.of(MessageUid.of(123456), metaData), EVENT_ID,
            !Added.IS_DELIVERY, Added.IS_APPENDED, Optional.empty());
    }

    static QuotaUsageUpdatedEvent quotaUsageUpdated(QuotaRoot quotaRoot, Quota<QuotaCountLimit, QuotaCountUsage> countQuota, Quota<QuotaSizeLimit, QuotaSizeUsage> sizeQuota) {
        return new QuotaUsageUpdatedEvent(EVENT_ID, USERNAME, quotaRoot, countQuota, sizeQuota, Instant.parse("2018-11-13T12:00:55Z"));
    }

    static String serializeField(Event event, String pointer) {
        try {
            return OBJECT_MAPPER.readTree(EVENT_SERIALIZER.toJson(event).json()).at(pointer).toString();
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    static DeserializationResult deserializeWithField(Event event, String pointer, String fieldAsJson) {
        try {
            ObjectNode json = (ObjectNode) OBJECT_MAPPER.readTree(EVENT_SERIALIZER.toJson(event).json());
            JsonPointer field = JsonPointer.compile(pointer);
            ((ObjectNode) json.at(field.head())).putRawValue(field.last().getMatchingProperty(), new RawValue(fieldAsJson));
            return EVENT_SERIALIZER.asEvent(json.toString());
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    static MessageMetaData readMetaData(String pointer, String fieldAsJson) {
        Added added = (Added) deserializeWithField(added(META_DATA), pointer, fieldAsJson).event();
        return added.getMetaData(MessageUid.of(123456));
    }
}
