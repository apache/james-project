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

import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.apache.james.event.json.EventFieldFixture.META_DATA_POINTER;
import static org.apache.james.event.json.EventFieldFixture.added;
import static org.apache.james.event.json.EventFieldFixture.metaData;
import static org.apache.james.event.json.EventFieldFixture.readMetaData;
import static org.apache.james.event.json.EventFieldFixture.serializeField;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.mail.Flags;

import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.ModSeq;
import org.apache.james.mailbox.model.TestMessageId;
import org.junit.jupiter.api.Test;

class FlagsTest {
    private static final String POINTER = META_DATA_POINTER + "/flags";

    private static String write(Flags value) {
        return serializeField(added(metaData(MessageUid.of(123456), ModSeq.of(35), value, TestMessageId.of(42))), POINTER);
    }

    private static Flags read(String json) {
        return readMetaData(POINTER, json).getFlags();
    }

    @Test
    void emptyFlagsShouldBeWellSerialized() {
        assertThatJson(write(new Flags()))
            .isEqualTo("{\"systemFlags\":[],\"userFlags\":[]}");
    }

    @Test
    void answeredShouldBeWellSerialized() {
        assertThatJson(write(new Flags(Flags.Flag.ANSWERED)))
            .isEqualTo("{\"systemFlags\":[\"Answered\"],\"userFlags\":[]}");
    }

    @Test
    void deletedShouldBeWellSerialized() {
        assertThatJson(write(new Flags(Flags.Flag.DELETED)))
            .isEqualTo("{\"systemFlags\":[\"Deleted\"],\"userFlags\":[]}");
    }

    @Test
    void draftShouldBeWellSerialized() {
        assertThatJson(write(new Flags(Flags.Flag.DRAFT)))
            .isEqualTo("{\"systemFlags\":[\"Draft\"],\"userFlags\":[]}");
    }

    @Test
    void flaggedShouldBeWellSerialized() {
        assertThatJson(write(new Flags(Flags.Flag.FLAGGED)))
            .isEqualTo("{\"systemFlags\":[\"Flagged\"],\"userFlags\":[]}");
    }

    @Test
    void recentShouldBeWellSerialized() {
        assertThatJson(write(new Flags(Flags.Flag.RECENT)))
            .isEqualTo("{\"systemFlags\":[\"Recent\"],\"userFlags\":[]}");
    }

    @Test
    void seenShouldBeWellSerialized() {
        assertThatJson(write(new Flags(Flags.Flag.SEEN)))
            .isEqualTo("{\"systemFlags\":[\"Seen\"],\"userFlags\":[]}");
    }

    @Test
    void userFlagShouldBeWellSerialized() {
        assertThatJson(write(new Flags("user flag")))
            .isEqualTo("{\"systemFlags\":[],\"userFlags\":[\"user flag\"]}");
    }

    @Test
    void emptyFlagsShouldBeWellDeSerialized() {
        assertThat(read("{\"systemFlags\":[],\"userFlags\":[]}"))
            .isEqualTo(new Flags());
    }

    @Test
    void answeredShouldBeWellDeSerialized() {
        assertThat(read("{\"systemFlags\":[\"Answered\"],\"userFlags\":[]}"))
            .isEqualTo(new Flags(Flags.Flag.ANSWERED));
    }

    @Test
    void deletedShouldBeWellDeSerialized() {
        assertThat(read("{\"systemFlags\":[\"Deleted\"],\"userFlags\":[]}"))
            .isEqualTo(new Flags(Flags.Flag.DELETED));
    }

    @Test
    void draftShouldBeWellDeSerialized() {
        assertThat(read("{\"systemFlags\":[\"Draft\"],\"userFlags\":[]}"))
            .isEqualTo(new Flags(Flags.Flag.DRAFT));
    }

    @Test
    void flaggedShouldBeWellDeSerialized() {
        assertThat(read("{\"systemFlags\":[\"Flagged\"],\"userFlags\":[]}"))
            .isEqualTo(new Flags(Flags.Flag.FLAGGED));
    }

    @Test
    void recentShouldBeWellDeSerialized() {
        assertThat(read("{\"systemFlags\":[\"Recent\"],\"userFlags\":[]}"))
            .isEqualTo(new Flags(Flags.Flag.RECENT));
    }

    @Test
    void seenShouldBeWellDeSerialized() {
        assertThat(read("{\"systemFlags\":[\"Seen\"],\"userFlags\":[]}"))
            .isEqualTo(new Flags(Flags.Flag.SEEN));
    }

    @Test
    void userFlagShouldBeWellDeSerialized() {
        assertThat(read("{\"systemFlags\":[],\"userFlags\":[\"user flag\"]}"))
            .isEqualTo(new Flags("user flag"));
    }

    @Test
    void deserializeShouldThrowWhenUnknownSystemFlag() {
        assertThatThrownBy(() -> read("{\"systemFlags\":[\"unknown\"],\"userFlags\":[]}"))
            .hasMessageStartingWith("Could not deserialize event: ");
    }

    @Test
    void deserializeShouldThrowWhenBadCaseSystemFlag() {
        assertThatThrownBy(() -> read("{\"systemFlags\":[\"AnSwErEd\"],\"userFlags\":[]}"))
            .hasMessageStartingWith("Could not deserialize event: ");
    }

    @Test
    void deserializeShouldThrowWhenNullSystemFlag() {
        assertThatThrownBy(() -> read("{\"systemFlags\":null,\"userFlags\":[]}"))
            .hasMessageStartingWith("Could not deserialize event: ");
    }

    @Test
    void deserializeShouldThrowWhenSystemFlagContainsNullElements() {
        assertThatThrownBy(() -> read("{\"systemFlags\":[null,\"Draft\"],\"userFlags\":[]}"))
            .hasMessageStartingWith("Could not deserialize event: ");
    }

    @Test
    void deserializeShouldThrowWhenSystemFlagContainsNotStringElements() {
        assertThatThrownBy(() -> read("{\"systemFlags\":[42,\"Draft\"],\"userFlags\":[]}"))
            .hasMessageStartingWith("Could not deserialize event: ");
    }

    @Test
    void deserializeShouldThrowWhenUserFlagsContainsNullElements() {
        assertThatThrownBy(() -> read("{\"systemFlags\":[],\"userFlags\":[null, \"a\"]}"))
            .hasMessageStartingWith("Could not deserialize event: ");
    }

    @Test
    void deserializeShouldThrowWhenUserFlagsContainsNonStringElements() {
        assertThatThrownBy(() -> read("{\"systemFlags\":[],\"userFlags\":[42, \"a\"]}"))
            .hasMessageStartingWith("Could not deserialize event: ");
    }

    @Test
    void deserializeShouldThrowWhenNoUserFlags() {
        assertThatThrownBy(() -> read("{\"systemFlags\":[]}"))
            .hasMessageStartingWith("Could not deserialize event: ");
    }

    @Test
    void deserializeShouldThrowWhenNoSystemFlags() {
        assertThatThrownBy(() -> read("{\"userFlags\":[]}"))
            .hasMessageStartingWith("Could not deserialize event: ");
    }
}
