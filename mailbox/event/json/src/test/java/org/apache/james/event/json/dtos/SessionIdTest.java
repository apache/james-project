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

import static org.apache.james.event.json.EventFieldFixture.MAILBOX_ADDED;
import static org.apache.james.event.json.EventFieldFixture.MAILBOX_ID;
import static org.apache.james.event.json.EventFieldFixture.MAILBOX_PATH;
import static org.apache.james.event.json.EventFieldFixture.USERNAME;
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.EventFieldFixture.serializeField;
import static org.apache.james.event.json.SerializerFixture.EVENT_ID;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.events.DeserializationResult;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.events.MailboxEvents.MailboxAdded;
import org.junit.jupiter.api.Test;

class SessionIdTest {
    private static String write(MailboxSession.SessionId value) {
        return serializeField(new MailboxAdded(value, USERNAME, MAILBOX_PATH, MAILBOX_ID, EVENT_ID), "/MailboxAdded/sessionId");
    }

    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(MAILBOX_ADDED, "/MailboxAdded/sessionId", json);
    }

    private static MailboxSession.SessionId read(String json) {
        return ((MailboxAdded) deserialize(json).event()).getSessionId();
    }

    @Test
    void sessionIdShouldBeWellSerialized() {
        assertThat(write(MailboxSession.SessionId.of(18)))
            .isEqualTo("18");
    }

    @Test
    void sessionIdShouldBeWellDeSerialized() {
        assertThat(read("18"))
            .isEqualTo(MailboxSession.SessionId.of(18));
    }

    @Test
    void sessionIdShouldReturnErrorWhenString() {
        assertThat(deserialize("\"18\"").isSuccess())
            .isFalse();
    }

    @Test
    void sessionIdShouldReturnErrorWhenNull() {
        assertThat(deserialize("null").isSuccess())
            .isFalse();
    }
}
