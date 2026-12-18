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
import static org.apache.james.event.json.EventFieldFixture.readMetaData;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.apache.james.events.DeserializationResult;
import org.apache.james.mailbox.model.MessageMetaData;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class MessageMetaDataTest {
    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(added(META_DATA), META_DATA_POINTER, json);
    }

    private static MessageMetaData read(String json) {
        return readMetaData(META_DATA_POINTER, json);
    }

    @Nested
    class StructureTest {
        @Test
        void deserializeShouldThrowWhenNoFlags() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"modSeq\": 35," +
                    "        \"size\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541Z\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deserializeShouldThrowWhenNoUid() {
            assertThatThrownBy(() -> read("{" +
                    "        \"modSeq\": 35," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"size\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541Z\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deserializeShouldThrowWhenNoModSeq() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"size\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541Z\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deserializeShouldThrowWhenNoSize() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"modSeq\": 35," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541Z\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deserializeShouldThrowWhenNoInternalDate() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"modSeq\": 35," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"size\": 45,  " +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deserializeShouldThrowWhenNoMessageId() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"modSeq\": 35," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"size\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541Z\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }
    }

    @Nested
    class ModSeqTest {
        @Test
        void deserializeShouldThrowWhenNullModSeq() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"modSeq\": null," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"size\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541Z\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deserializeShouldThrowWhenStringModSeq() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"modSeq\": \"42\"," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"size\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541Z\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }
    }

    @Nested
    class SizeTest {
        @Test
        void deserializeShouldThrowWhenNullSize() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": null," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541Z\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deserializeShouldThrowWhenStringSize() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": \"42\"," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541Z\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }
    }

    @Nested
    class DeserializationErrorOnInternalDate {
        @Test
        void deSerializeShouldThrowWhenInternalDateIsNotInISOFormatBecauseOfMissingTWord() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": 42," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"2018-12-14 12:52:36+07:00\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deSerializeShouldThrowWhenInternalDateContainsOnlyDate() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": 42," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"2018-12-14\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deSerializeShouldThrowWhenInternalDateIsMissingHourPart() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": 42," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"2018-12-14TZ\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deSerializeShouldFailWhenInternalDateIsMissingTimeZone() {
            assertThat(deserialize("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": 42," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51.541\"," +
                    "        \"messageId\": \"42\"" +
                    "}").isSuccess())
                .isFalse();
        }

        @Test
        void deSerializeShouldThrowWhenInternalDateIsMissingHours() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": 42," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"2018-12-14Z\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deSerializeShouldThrowWhenInternalDateIsEmpty() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": 42," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"\"," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deSerializeShouldThrowWhenInternalDateIsNull() {
            assertThatThrownBy(() -> read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": 42," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": null," +
                    "        \"messageId\": \"42\"" +
                    "}"))
                .hasMessageStartingWith("Could not deserialize event: ");
        }

        @Test
        void deSerializeShouldParseValidISOInstants() {
            assertThat(read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": 42," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51+00:00\"," +
                    "        \"messageId\": \"42\"" +
                    "}")
                    .getInternalDate().toInstant())
                .isEqualTo(Instant.parse("2018-12-14T09:41:51Z"));
        }

        @Test
        void deSerializeShouldParseWhenInternalDateIsMissingMilliSeconds() {
            assertThat(read("{" +
                    "        \"uid\": 123456," +
                    "        \"size\": 42," +
                    "        \"flags\": {" +
                    "          \"systemFlags\":[\"Answered\",\"Draft\"], " +
                    "          \"userFlags\":[\"User Custom Flag\"]}," +
                    "        \"modSeq\": 45,  " +
                    "        \"internalDate\": \"2018-12-14T09:41:51+00:00\"," +
                    "        \"messageId\": \"42\"" +
                    "}")
                    .getInternalDate().toInstant())
                .isEqualTo(Instant.parse("2018-12-14T09:41:51Z"));
        }
    }
}