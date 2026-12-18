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

package org.apache.james.event.json.dtos;

import static org.apache.james.event.json.EventFieldFixture.MAILBOX_ID;
import static org.apache.james.event.json.EventFieldFixture.MAILBOX_PATH;
import static org.apache.james.event.json.EventFieldFixture.SESSION_ID;
import static org.apache.james.event.json.EventFieldFixture.USERNAME;
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.SerializerFixture.EVENT_ID;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.events.DeserializationResult;
import org.apache.james.mailbox.acl.ACLDiff;
import org.apache.james.mailbox.events.MailboxEvents.MailboxACLUpdated;
import org.apache.james.mailbox.model.MailboxACL;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableMap;

class ACLDiffTest {
    private static final MailboxACLUpdated ACL_UPDATED = new MailboxACLUpdated(SESSION_ID, USERNAME, MAILBOX_PATH, new ACLDiff(new MailboxACL(), new MailboxACL()), MAILBOX_ID, EVENT_ID);

    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(ACL_UPDATED, "/MailboxACLUpdated/aclDiff", json);
    }

    private static ACLDiff read(String json) {
        return ((MailboxACLUpdated) deserialize(json).event()).getAclDiff();
    }

    private static DeserializationResult deserializeEntryKey(String entryKey) {
        return deserializeWithField(ACL_UPDATED, "/MailboxACLUpdated/aclDiff/newACL", "{\"" + entryKey + "\":\"a\"}");
    }

    private static DeserializationResult deserializeRights(String json) {
        return deserializeWithField(ACL_UPDATED, "/MailboxACLUpdated/aclDiff/newACL", "{\"$any\":" + json + "}");
    }

    @Test
    void deSerializeShouldThrowWhenNewACLIsMissing() {
        assertThat(deserialize(
            "{\"oldACL\":{}}").isSuccess())
            .isFalse();
    }

    @Test
    void deSerializeShouldAcceptDoubleRight() {
        assertThat(read(
            "{\"oldACL\":{\"$any\":\"aa\"},\"newACL\":{}}"))
            .isEqualTo(new ACLDiff(new MailboxACL(ImmutableMap.of(
                new MailboxACL.EntryKey("any", MailboxACL.NameType.group, false),
                new MailboxACL.Rfc4314Rights(MailboxACL.Right.Administer))),
                new MailboxACL()));
    }

    @Test
    void deSerializeShouldAcceptEmptyRight() {
        assertThat(read(
            "{\"oldACL\":{\"$any\":\"\"},\"newACL\":{}}"))
            .isEqualTo(new ACLDiff(new MailboxACL(ImmutableMap.of(
                new MailboxACL.EntryKey("any", MailboxACL.NameType.group, false),
                new MailboxACL.Rfc4314Rights())),
                new MailboxACL()));
    }

    @Test
    void deSerializeShouldThrowWhenOldACLIsMissing() {
        assertThat(deserialize(
            "{\"newACL\":{}}").isSuccess())
            .isFalse();
    }

    @Nested
    class EntryKeyTest {
        @Test
        void deSerializeShouldFailWhenNotIncludedNameInEntryKey() {
            assertThat(deserializeEntryKey("$").isSuccess())
                .isFalse();
        }

        @Test
        void deSerializeShouldFailWhenNameInEntryKeyIsEmpty() {
            assertThat(deserializeEntryKey("").isSuccess())
                .isFalse();
        }

        @Test
        void deSerializeShouldFailWhenNameInEntryKeyIsNotWellFormatted() {
            assertThat(deserializeEntryKey("-").isSuccess())
                .isFalse();
        }
    }

    @Nested
    class RightTest {
        @Test
        void deSerializeShouldFailWhenUnsupportedRightInNewACL() {
            assertThat(deserializeRights("\"unsupported\"").isSuccess())
                .isFalse();
        }

        @Test
        void deSerializeShouldThrowWhenNull() {
            assertThat(deserializeRights("null").isSuccess())
                .isFalse();
        }

        @Test
        void deSerializeShouldThrowWhenRightIsNotString() {
            assertThat(deserializeRights("18").isSuccess())
                .isFalse();
        }
    }
}
