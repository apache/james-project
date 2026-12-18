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
import org.apache.james.mailbox.events.MailboxEvents.FlagsUpdated;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

class UpdatedFlagsTest {
    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(new FlagsUpdated(SESSION_ID, USERNAME, MAILBOX_PATH, MAILBOX_ID, ImmutableList.of(), EVENT_ID),
            "/FlagsUpdated/updatedFlags", "[" + json + "]");
    }

    @Test
    void flagsUpdatedShouldBeWellDeSerialized() {
        assertThat(deserialize(
            "      {" +
                "        \"uid\": 123456," +
                "        \"modSeq\": 35," +
                "        \"oldFlags\": {\"systemFlags\":[\"Deleted\",\"Seen\"],\"userFlags\":[\"Old Flag 1\"]}," +
                "        \"newFlags\": {\"systemFlags\":[\"Answered\",\"Draft\"],\"userFlags\":[\"New Flag 1\"]}" +
                "      }").isSuccess())
            .isTrue();
    }

    @Test
    void flagsUpdatedShouldThrowWhenMoqSeqIsAString() {
        assertThat(deserialize(
            "      {" +
                "        \"uid\": 123456," +
                "        \"modSeq\": \"35\"," +
                "        \"oldFlags\": {\"systemFlags\":[\"Deleted\",\"Seen\"],\"userFlags\":[\"Old Flag 1\"]}," +
                "        \"newFlags\": {\"systemFlags\":[\"Answered\",\"Draft\"],\"userFlags\":[\"New Flag 1\"]}" +
                "      }").isSuccess())
            .isFalse();
    }

    @Test
    void flagsUpdatedShouldThrowWhenMoqSeqIsNull() {
        assertThat(deserialize(
            "      {" +
                "        \"uid\": 123456," +
                "        \"modSeq\": null," +
                "        \"oldFlags\": {\"systemFlags\":[\"Deleted\",\"Seen\"],\"userFlags\":[\"Old Flag 1\"]}," +
                "        \"newFlags\": {\"systemFlags\":[\"Answered\",\"Draft\"],\"userFlags\":[\"New Flag 1\"]}" +
                "      }").isSuccess())
            .isFalse();
    }

    @Test
    void flagsUpdatedShouldThrowWhenMoqSeqIsNotAnInteger() {
        assertThat(deserialize(
            "      {" +
                "        \"uid\": 123456," +
                "        \"modSeq\": 35.2567454," +
                "        \"oldFlags\": {\"systemFlags\":[\"Deleted\",\"Seen\"],\"userFlags\":[\"Old Flag 1\"]}," +
                "        \"newFlags\": {\"systemFlags\":[\"Answered\",\"Draft\"],\"userFlags\":[\"New Flag 1\"]}" +
                "      }").isSuccess())
            .isFalse();
    }

    @Test
    void flagsUpdatedShouldThrowWhenOldFlagIsMissing() {
        assertThat(deserialize(
            "      {" +
                "        \"uid\": 123456," +
                "        \"modSeq\": 35," +
                "        \"newFlags\": {\"systemFlags\":[\"Answered\",\"Draft\"],\"userFlags\":[\"New Flag 1\"]}" +
                "      }").isSuccess())
            .isFalse();
    }

    @Test
    void flagsUpdatedShouldThrowWhenNewFlagIsMissing() {
        assertThat(deserialize(
            "      {" +
                "        \"uid\": 123456," +
                "        \"modSeq\": 35," +
                "        \"oldFlags\": {\"systemFlags\":[\"Deleted\",\"Seen\"],\"userFlags\":[\"Old Flag 1\"]}" +
                "      }").isSuccess())
            .isFalse();
    }
}
