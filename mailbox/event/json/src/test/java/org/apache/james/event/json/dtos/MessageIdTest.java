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

import static org.apache.james.event.json.EventFieldFixture.META_DATA;
import static org.apache.james.event.json.EventFieldFixture.META_DATA_POINTER;
import static org.apache.james.event.json.EventFieldFixture.added;
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.EventFieldFixture.metaData;
import static org.apache.james.event.json.EventFieldFixture.readMetaData;
import static org.apache.james.event.json.EventFieldFixture.serializeField;
import static org.assertj.core.api.Assertions.assertThat;

import jakarta.mail.Flags;

import org.apache.james.events.DeserializationResult;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.ModSeq;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.TestMessageId;
import org.junit.jupiter.api.Test;

class MessageIdTest {
    private static final String POINTER = META_DATA_POINTER + "/messageId";

    private static String write(TestMessageId value) {
        return serializeField(added(metaData(MessageUid.of(123456), ModSeq.of(35), new Flags(), value)), POINTER);
    }

    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(added(META_DATA), POINTER, json);
    }

    private static MessageId read(String json) {
        return readMetaData(POINTER, json).getMessageId();
    }

    @Test
    void messageIdShouldBeWellSerialized() {
        assertThat(write(TestMessageId.of(18)))
            .isEqualTo("\"18\"");
    }

    @Test
    void messageIdShouldBeWellDeSerialized() {
        assertThat(read("\"18\""))
            .isEqualTo(TestMessageId.of(18));
    }

    @Test
    void messageIdDeserializationShouldReturnErrorWhenNumber() {
        assertThat(deserialize("18").isSuccess())
            .isFalse();
    }

    @Test
    void messageIdDeserializationShouldReturnErrorWhenNull() {
        assertThat(deserialize("null").isSuccess())
            .isFalse();
    }

    @Test
    void messageIdDeserializationShouldFailWhenInvalid() {
        assertThat(deserialize("\"invalid\"").isSuccess())
            .isFalse();
    }
}
