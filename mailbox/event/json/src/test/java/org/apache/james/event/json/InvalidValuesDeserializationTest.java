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

import static org.apache.james.event.json.EventFieldFixture.COUNT_QUOTA;
import static org.apache.james.event.json.EventFieldFixture.META_DATA;
import static org.apache.james.event.json.EventFieldFixture.META_DATA_POINTER;
import static org.apache.james.event.json.EventFieldFixture.QUOTA_ROOT;
import static org.apache.james.event.json.EventFieldFixture.SIZE_QUOTA;
import static org.apache.james.event.json.EventFieldFixture.added;
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.EventFieldFixture.quotaUsageUpdated;
import static org.apache.james.event.json.SerializerFixture.EVENT_SERIALIZER;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class InvalidValuesDeserializationTest {
    private static String aclUpdatedJson(String eventId, String user, String aclKey, String rights) {
        return "{\"MailboxACLUpdated\":{" +
            "\"eventId\":\"" + eventId + "\"," +
            "\"mailboxPath\":{\"namespace\":\"#private\",\"user\":\"bob\",\"name\":\"mailboxName\"}," +
            "\"aclDiff\":{\"oldACL\":{},\"newACL\":{\"" + aclKey + "\":\"" + rights + "\"}}," +
            "\"mailboxId\":\"23\",\"sessionId\":6,\"user\":\"" + user + "\"}}";
    }

    private static final String VALID_EVENT_ID = "6e0dd59d-660e-4d9b-b22f-0354479f47b4";

    @Test
    void validJsonShouldBeDeserialized() {
        assertThat(EVENT_SERIALIZER.asEvent(aclUpdatedJson(VALID_EVENT_ID, "user", "$any", "a")).isSuccess())
            .isTrue();
    }

    @Test
    void invalidRightShouldBeAFailure() {
        assertThat(EVENT_SERIALIZER.asEvent(aclUpdatedJson(VALID_EVENT_ID, "user", "$any", "a|")).isSuccess())
            .isFalse();
    }

    @Test
    void invalidEntryKeyShouldBeAFailure() {
        assertThat(EVENT_SERIALIZER.asEvent(aclUpdatedJson(VALID_EVENT_ID, "user", "", "a")).isSuccess())
            .isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"a@", "@d", "a@-d", "a@d.1x"})
    void invalidUserShouldBeAFailure(String user) {
        assertThat(EVENT_SERIALIZER.asEvent(aclUpdatedJson(VALID_EVENT_ID, user, "$any", "a")).isSuccess())
            .isFalse();
    }

    @Test
    void invalidEventIdShouldBeAFailure() {
        assertThat(EVENT_SERIALIZER.asEvent(aclUpdatedJson("6e0d", "user", "$any", "a")).isSuccess())
            .isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{\"MailboxACLUpdated\":", "{\"type\":\"org.apache.james.jmap.change.StateChangeEvent\"}"})
    void unreadableJsonShouldBeAFailure(String json) {
        assertThat(EVENT_SERIALIZER.asEvent(json).isSuccess())
            .isFalse();
    }

    @Test
    void invalidQuotaScopeShouldBeAFailure() {
        assertThat(deserializeWithField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA), "/QuotaUsageUpdatedEvent/countQuota/limits", "{\"Doma\":1}").isSuccess())
            .isFalse();
    }

    @Test
    void invalidQuotaRootShouldBeAFailure() {
        assertThat(deserializeWithField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA), "/QuotaUsageUpdatedEvent/quotaRoot", "\"#privatefoo\"").isSuccess())
            .isFalse();
    }

    @Test
    void negativeModSeqShouldBeAFailure() {
        assertThat(deserializeWithField(added(META_DATA), META_DATA_POINTER + "/modSeq", "-1").isSuccess())
            .isFalse();
    }

    @Test
    void invalidMessageUidKeyShouldBeAFailure() {
        String json = "{\"Expunged\":{" +
            "\"eventId\":\"" + VALID_EVENT_ID + "\"," +
            "\"mailboxPath\":{\"namespace\":\"#private\",\"user\":\"bob\",\"name\":\"mailboxName\"}," +
            "\"mailboxId\":\"18\",\"sessionId\":42,\"user\":\"user\"," +
            "\"expunged\":{\"1234u6\":{\"uid\":123456,\"modSeq\":35,\"flags\":{\"systemFlags\":[],\"userFlags\":[]}," +
            "\"size\":45,\"internalDate\":\"2018-12-14T09:41:51.541Z\",\"messageId\":\"42\",\"threadId\":\"42\"}}}}";

        assertThat(EVENT_SERIALIZER.asEvent(json).isSuccess())
            .isFalse();
    }

    @Test
    void dateWithoutOffsetShouldBeAFailure() {
        String json = "{\"Expunged\":{" +
            "\"eventId\":\"" + VALID_EVENT_ID + "\"," +
            "\"mailboxPath\":{\"namespace\":\"#private\",\"user\":\"bob\",\"name\":\"mailboxName\"}," +
            "\"mailboxId\":\"18\",\"sessionId\":42,\"user\":\"user\"," +
            "\"expunged\":{\"123456\":{\"uid\":123456,\"modSeq\":35,\"flags\":{\"systemFlags\":[],\"userFlags\":[]}," +
            "\"size\":45,\"internalDate\":\"2018-12-14T09:41:51.541\",\"messageId\":\"42\",\"threadId\":\"42\"}}}}";

        assertThat(EVENT_SERIALIZER.asEvent(json).isSuccess())
            .isFalse();
    }
}
