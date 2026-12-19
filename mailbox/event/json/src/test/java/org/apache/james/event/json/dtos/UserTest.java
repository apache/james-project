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
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.EventFieldFixture.serializeField;
import static org.apache.james.event.json.SerializerFixture.EVENT_ID;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.core.Username;
import org.apache.james.events.DeserializationResult;
import org.apache.james.mailbox.events.MailboxEvents.MailboxAdded;
import org.junit.jupiter.api.Test;

class UserTest {
    private static String write(Username value) {
        return serializeField(new MailboxAdded(SESSION_ID, value, MAILBOX_PATH, MAILBOX_ID, EVENT_ID), "/MailboxAdded/user");
    }

    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(MAILBOX_ADDED, "/MailboxAdded/user", json);
    }

    private static Username read(String json) {
        return deserialize(json).event().getUsername();
    }

    @Test
    void userShouldBeWellSerialized() {
        assertThat(write(Username.of("bob")))
            .isEqualTo("\"bob\"");
    }

    @Test
    void userShouldBeWellDeSerialized() {
        assertThat(read("\"bob\""))
            .isEqualTo(Username.of("bob"));
    }

    @Test
    void userShouldBeWellSerializedWhenVirtualHosting() {
        assertThat(write(Username.of("bob@domain")))
            .isEqualTo("\"bob@domain\"");
    }

    @Test
    void userShouldBeWellDeSerializedWhenVirtualHosting() {
        assertThat(read("\"bob@domain\""))
            .isEqualTo(Username.of("bob@domain"));
    }

    @Test
    void userDeserializationShouldReturnErrorWhenNumber() {
        assertThat(deserialize("18").isSuccess())
            .isFalse();
    }

    @Test
    void userDeserializationShouldReturnErrorWhenNull() {
        assertThat(deserialize("null").isSuccess())
            .isFalse();
    }

    @Test
    void userDeserializationShouldFailWhenBadUsername() {
        assertThat(deserialize("\"bob@bad@bad\"").isSuccess())
            .isFalse();
    }

    @Test
    void userDeserializationShouldFailWhenEmpty() {
        assertThat(deserialize("\"\"").isSuccess())
            .isFalse();
    }
}
