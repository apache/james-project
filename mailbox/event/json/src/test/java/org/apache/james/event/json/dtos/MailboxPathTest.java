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
import static org.apache.james.event.json.EventFieldFixture.MAILBOX_ADDED;
import static org.apache.james.event.json.EventFieldFixture.MAILBOX_ID;
import static org.apache.james.event.json.EventFieldFixture.SESSION_ID;
import static org.apache.james.event.json.EventFieldFixture.USERNAME;
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.EventFieldFixture.serializeField;
import static org.apache.james.event.json.SerializerFixture.EVENT_ID;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.core.Username;
import org.apache.james.events.DeserializationResult;
import org.apache.james.mailbox.events.MailboxEvents.MailboxAdded;
import org.apache.james.mailbox.model.MailboxConstants;
import org.apache.james.mailbox.model.MailboxPath;
import org.junit.jupiter.api.Test;

class MailboxPathTest {
    private static final String MAILBOX_NAME = "mailboxName";
    public static final Username USER = Username.of("user");
    private static final MailboxPath MAILBOX_PATH = new MailboxPath(MailboxConstants.USER_NAMESPACE, USER, MAILBOX_NAME);

    private static String write(MailboxPath value) {
        return serializeField(new MailboxAdded(SESSION_ID, USERNAME, value, MAILBOX_ID, EVENT_ID), "/MailboxAdded/mailboxPath");
    }

    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(MAILBOX_ADDED, "/MailboxAdded/mailboxPath", json);
    }

    private static MailboxPath read(String json) {
        return ((MailboxAdded) deserialize(json).event()).getMailboxPath();
    }

    @Test
    void mailboxPathShouldBeWellSerialized() {
        assertThatJson(write(MAILBOX_PATH))
            .isEqualTo(
                "{" +
                    "  \"namespace\":\"#private\"," +
                    "  \"user\":\"user\"," +
                    "  \"name\":\"mailboxName\"" +
                    "}");
    }

    @Test
    void mailboxPathWithEmptyNamespaceShouldBeWellSerialized() {
        assertThatJson(write(new MailboxPath("", USER, MAILBOX_NAME)))
            .isEqualTo(
                "{" +
                    "  \"namespace\":\"#private\"," +
                    "  \"user\":\"user\"," +
                    "  \"name\":\"mailboxName\"" +
                    "}");
    }

    @Test
    void mailboxPathWithShouldBeWellDeSerialized() {
        assertThat(read("{" +
            "  \"namespace\":\"#private\"," +
            "  \"user\":\"user\"," +
            "  \"name\":\"mailboxName\"" +
            "}"))
            .isEqualTo(new MailboxPath(MailboxConstants.USER_NAMESPACE, USER, MAILBOX_NAME));
    }

    @Test
    void mailboxPathDeserializationShouldDefaultToUserNamespaceWhenNoNamespace() {
        assertThat(read("{" +
                "  \"user\":\"user\"," +
                "  \"name\":\"mailboxName\"" +
                "}"))
            .isEqualTo(new MailboxPath(MailboxConstants.USER_NAMESPACE, USER, MAILBOX_NAME));
    }

    @Test
    void mailboxPathDeserializationShouldDefaultToUserNamespaceWhenNullNamespace() {
        assertThat(read("{" +
                "  \"namespace\":null," +
                "  \"user\":\"user\"," +
                "  \"name\":\"mailboxName\"" +
                "}"))
            .isEqualTo(new MailboxPath(MailboxConstants.USER_NAMESPACE, USER, MAILBOX_NAME));
    }

    @Test
    void mailboxPathDeserializationShouldFailWhenLongNamespace() {
        assertThat(deserialize("{" +
            "  \"namespace\":18," +
            "  \"user\":\"user\"," +
            "  \"name\":\"mailboxName\"" +
            "}").isSuccess())
            .isFalse();
    }

    @Test
    void mailboxPathDeserializationShouldFailWhenLongUser() {
        assertThat(deserialize("{" +
            "  \"namespace\":\"#private\"," +
            "  \"user\":42," +
            "  \"name\":\"mailboxName\"" +
            "}").isSuccess())
            .isFalse();
    }

    @Test
    void mailboxPathDeserializationShouldFailWhenMissingMailboxName() {
        assertThat(deserialize("{" +
            "  \"namespace\":\"#private\"," +
            "  \"user\":\"user\"" +
            "}").isSuccess())
            .isFalse();
    }

    @Test
    void mailboxPathDeserializationShouldFailWhenNullMailboxName() {
        assertThat(deserialize("{" +
            "  \"namespace\":\"#private\"," +
            "  \"user\":\"user\"," +
            "  \"name\":null" +
            "}").isSuccess())
            .isFalse();
    }

    @Test
    void mailboxPathDeserializationShouldFailWhenLongMailboxName() {
        assertThat(deserialize("{" +
            "  \"namespace\":\"#private\"," +
            "  \"user\":\"user\"," +
            "  \"name\":42" +
            "}").isSuccess())
            .isFalse();
    }

}
