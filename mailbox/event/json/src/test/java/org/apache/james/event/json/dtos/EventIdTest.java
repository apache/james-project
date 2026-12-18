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
import static org.apache.james.event.json.EventFieldFixture.SESSION_ID;
import static org.apache.james.event.json.EventFieldFixture.USERNAME;
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.EventFieldFixture.serializeField;
import static org.apache.james.event.json.SerializerFixture.EVENT_ID;
import static org.apache.james.event.json.SerializerFixture.SERIALIZED_EVENT_ID;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.events.DeserializationResult;
import org.apache.james.events.Event.EventId;
import org.apache.james.mailbox.events.MailboxEvents.MailboxAdded;
import org.junit.jupiter.api.Test;

class EventIdTest {
    private static String write(EventId value) {
        return serializeField(new MailboxAdded(SESSION_ID, USERNAME, MAILBOX_PATH, MAILBOX_ID, value), "/MailboxAdded/eventId");
    }

    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(MAILBOX_ADDED, "/MailboxAdded/eventId", json);
    }

    private static EventId read(String json) {
        return deserialize(json).event().getEventId();
    }

    @Test
    void eventIdShouldBeWellSerialized() {
        assertThat(write(EVENT_ID))
            .isEqualTo("\"" + SERIALIZED_EVENT_ID + "\"");
    }

    @Test
    void eventIdShouldBeWellDeSerialized() {
        assertThat(read("\"" + SERIALIZED_EVENT_ID + "\""))
            .isEqualTo(EVENT_ID);
    }

    @Test
    void eventIdDeserializationShouldReturnErrorWhenNumber() {
        assertThat(deserialize("18").isSuccess())
            .isFalse();
    }

    @Test
    void eventIdDeserializationShouldReturnErrorWhenNull() {
        assertThat(deserialize("null").isSuccess())
            .isFalse();
    }

    @Test
    void eventIdDeserializationShouldFailWhenInvalid() {
        assertThat(deserialize("\"invalid\"").isSuccess())
            .isFalse();
    }
}
