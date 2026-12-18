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
import static org.apache.james.event.json.SerializerFixture.EVENT_ID;
import static org.apache.james.event.json.SerializerFixture.EVENT_SERIALIZER;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;

import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.mailbox.MailboxSession.SessionId;
import org.apache.james.mailbox.events.MailboxEvents.MailboxSubscribedEvent;
import org.apache.james.mailbox.events.MailboxEvents.MailboxUnsubscribedEvent;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.TestId;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class MailboxSubscriptionSerializationTest {
    private static final Username USERNAME = Username.of("user");
    private static final MailboxPath PATH = MailboxPath.forUser(Username.of("bob"), "mailboxName");

    private static String json(String type) {
        return "{" +
            "  \"" + type + "\":{" +
            "    \"eventId\":\"6e0dd59d-660e-4d9b-b22f-0354479f47b4\"," +
            "    \"mailboxPath\":{" +
            "      \"namespace\":\"#private\"," +
            "      \"user\":\"bob\"," +
            "      \"name\":\"mailboxName\"" +
            "     }," +
            "     \"mailboxId\":\"18\"," +
            "     \"user\":\"user\"," +
            "     \"sessionId\":42" +
            "  }" +
            "}";
    }

    static Stream<Arguments> events() {
        return Stream.of(
            Arguments.of(new MailboxSubscribedEvent(SessionId.of(42), USERNAME, PATH, TestId.of(18), EVENT_ID), json("MailboxSubscribedEvent")),
            Arguments.of(new MailboxUnsubscribedEvent(SessionId.of(42), USERNAME, PATH, TestId.of(18), EVENT_ID), json("MailboxUnSubscribedEvent")));
    }

    @ParameterizedTest
    @MethodSource("events")
    void eventShouldBeWellSerialized(Event event, String json) {
        assertThatJson(EVENT_SERIALIZER.toJson(event).json())
            .isEqualTo(json);
    }

    @ParameterizedTest
    @MethodSource("events")
    void eventShouldBeWellDeserialized(Event event, String json) {
        assertThat(EVENT_SERIALIZER.asEvent(json).event())
            .isEqualTo(event);
    }
}
