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

import java.time.Instant;
import java.util.Optional;

import jakarta.mail.Flags;

import org.apache.james.core.Username;
import org.apache.james.mailbox.FlagsBuilder;
import org.apache.james.mailbox.events.MailboxEvents.MessageContentDeletionEvent;
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.TestId;
import org.apache.james.mailbox.model.TestMessageId;
import org.junit.jupiter.api.Test;

class MessageContentDeletionSerializationTest {
    private static MailboxACL asMailboxACL(Username username, MailboxACL.Right right) {
        try {
            return new MailboxACL()
                .union(MailboxACL.EntryKey.createUserEntryKey(username), new MailboxACL.Rfc4314Rights(right));
        } catch (UnsupportedRightException e) {
            throw new RuntimeException(e);
        }
    }

    private static final Username USERNAME = Username.of("user@domain.tld");
    private static final MailboxId MAILBOX_ID = TestId.of(18);
    private static final MessageId MESSAGE_ID = TestMessageId.of(42);
    private static final long SIZE = 12345L;
    private static final Instant INTERNAL_DATE = Instant.parse("2024-12-15T08:23:45Z");
    private static final MailboxACL MAILBOX_ACL = asMailboxACL(Username.of("bob@domain.tld"), MailboxACL.Right.Read);
    private static final Flags FLAGS = new FlagsBuilder()
        .add(Flags.Flag.FLAGGED)
        .add("$Forwarded")
        .build();
    private static final boolean HAS_ATTACHMENTS = true;
    private static final Optional<String> HEADER_BLOB_ID = Optional.of("header-blob-id");
    private static final Optional<String> HEADER_CONTENT = Optional.of("Header: value");
    private static final Optional<String> EMPTY_HEADER_CONTENT = Optional.empty();
    private static final String BODY_BLOB_ID = "body-blob-id";
    private static final Optional<String> MAILBOX_PATH = Optional.of("#TeamMailbox:team-mailbox@domain.tld:sales");

    private static final MessageContentDeletionEvent EVENT_WITH_MAILBOX_PATH = new MessageContentDeletionEvent(
        EVENT_ID,
        USERNAME,
        MAILBOX_ID,
        MAILBOX_ACL,
        MESSAGE_ID,
        SIZE,
        INTERNAL_DATE,
        FLAGS,
        HAS_ATTACHMENTS,
        HEADER_BLOB_ID,
        HEADER_CONTENT,
        BODY_BLOB_ID,
        MAILBOX_PATH);

    private static final String JSON_WITH_MAILBOX_PATH = """
        {
            "MessageContentDeletionEvent": {
                "eventId": "6e0dd59d-660e-4d9b-b22f-0354479f47b4",
                "username": "user@domain.tld",
                "size": 12345,
                "hasAttachments": true,
                "internalDate": "2024-12-15T08:23:45Z",
                "flags": {
                    "systemFlags": ["Flagged"],
                    "userFlags": ["$Forwarded"]
                },
                "mailboxId": "18",
                "mailboxACL": {
                    "entries": {
                        "bob@domain.tld": "r"
                    }
                },
                "headerBlobId": "header-blob-id",
                "messageId": "42",
                "bodyBlobId": "body-blob-id",
                "headerContent": "Header: value",
                "mailboxPath": "#TeamMailbox:team-mailbox@domain.tld:sales"
            }
        }
        """;

    private static final MessageContentDeletionEvent EVENT_WITH_DEFERRED_BLOB_DELETION = new MessageContentDeletionEvent(
        EVENT_ID,
        USERNAME,
        MAILBOX_ID,
        MAILBOX_ACL,
        MESSAGE_ID,
        SIZE,
        INTERNAL_DATE,
        FLAGS,
        HAS_ATTACHMENTS,
        HEADER_BLOB_ID,
        HEADER_CONTENT,
        BODY_BLOB_ID,
        Optional.empty(),
        true);

    private static final String JSON_WITH_DEFERRED_BLOB_DELETION = """
        {
            "MessageContentDeletionEvent": {
                "eventId": "6e0dd59d-660e-4d9b-b22f-0354479f47b4",
                "username": "user@domain.tld",
                "size": 12345,
                "hasAttachments": true,
                "internalDate": "2024-12-15T08:23:45Z",
                "flags": {
                    "systemFlags": ["Flagged"],
                    "userFlags": ["$Forwarded"]
                },
                "mailboxId": "18",
                "mailboxACL": {
                    "entries": {
                        "bob@domain.tld": "r"
                    }
                },
                "headerBlobId": "header-blob-id",
                "messageId": "42",
                "bodyBlobId": "body-blob-id",
                "headerContent": "Header: value",
                "deferredBlobDeletion": true
            }
        }
        """;

    private static final MessageContentDeletionEvent EVENT = new MessageContentDeletionEvent(
        EVENT_ID,
        USERNAME,
        MAILBOX_ID,
        MAILBOX_ACL,
        MESSAGE_ID,
        SIZE,
        INTERNAL_DATE,
        FLAGS,
        HAS_ATTACHMENTS,
        HEADER_BLOB_ID,
        HEADER_CONTENT,
        BODY_BLOB_ID,
        Optional.empty());

    private static final MessageContentDeletionEvent EVENT_WITHOUT_HEADER_CONTENT = new MessageContentDeletionEvent(
        EVENT_ID,
        USERNAME,
        MAILBOX_ID,
        MAILBOX_ACL,
        MESSAGE_ID,
        SIZE,
        INTERNAL_DATE,
        FLAGS,
        HAS_ATTACHMENTS,
        HEADER_BLOB_ID,
        EMPTY_HEADER_CONTENT,
        BODY_BLOB_ID,
        Optional.empty());

    private static final String JSON = """
        {
            "MessageContentDeletionEvent": {
                "eventId": "6e0dd59d-660e-4d9b-b22f-0354479f47b4",
                "username": "user@domain.tld",
                "size": 12345,
                "hasAttachments": true,
                "internalDate": "2024-12-15T08:23:45Z",
                "flags": {
                    "systemFlags": ["Flagged"],
                    "userFlags": ["$Forwarded"]
                },
                "mailboxId": "18",
                "mailboxACL": {
                    "entries": {
                        "bob@domain.tld": "r"
                    }
                },
                "headerBlobId": "header-blob-id",
                "messageId": "42",
                "bodyBlobId": "body-blob-id",
                "headerContent": "Header: value"
            }
        }
        """;

    private static final String JSON_WITHOUT_FLAGS = """
        {
            "MessageContentDeletionEvent": {
                "eventId": "6e0dd59d-660e-4d9b-b22f-0354479f47b4",
                "username": "user@domain.tld",
                "size": 12345,
                "hasAttachments": true,
                "internalDate": "2024-12-15T08:23:45Z",
                "mailboxId": "18",
                "mailboxACL": {
                    "entries": {
                        "bob@domain.tld": "r"
                    }
                },
                "headerBlobId": "header-blob-id",
                "messageId": "42",
                "bodyBlobId": "body-blob-id"
            }
        }
        """;

    private static final String LEGACY_JSON_WITHOUT_MAILBOX_ACL = """
        {
            "MessageContentDeletionEvent": {
                "eventId": "6e0dd59d-660e-4d9b-b22f-0354479f47b4",
                "username": "user@domain.tld",
                "size": 12345,
                "hasAttachments": true,
                "internalDate": "2024-12-15T08:23:45Z",
                "flags": {
                    "systemFlags": ["Flagged"],
                    "userFlags": ["$Forwarded"]
                },
                "mailboxId": "18",
                "headerBlobId": "header-blob-id",
                "messageId": "42",
                "bodyBlobId": "body-blob-id",
                "headerContent": "Header: value"
            }
        }
        """;

    private static final String JSON_WITHOUT_HEADER_CONTENT = """
        {
            "MessageContentDeletionEvent": {
                "eventId": "6e0dd59d-660e-4d9b-b22f-0354479f47b4",
                "username": "user@domain.tld",
                "size": 12345,
                "hasAttachments": true,
                "internalDate": "2024-12-15T08:23:45Z",
                "flags": {
                    "systemFlags": ["Flagged"],
                    "userFlags": ["$Forwarded"]
                },
                "mailboxId": "18",
                "mailboxACL": {
                    "entries": {
                        "bob@domain.tld": "r"
                    }
                },
                "headerBlobId": "header-blob-id",
                "messageId": "42",
                "bodyBlobId": "body-blob-id"
            }
        }
        """;

    @Test
    void messageContentDeletionEventShouldBeWellSerialized() {
        assertThatJson(EVENT_SERIALIZER.toJson(EVENT).json()).isEqualTo(JSON);
        assertThatJson(EVENT_SERIALIZER.toJson(EVENT_WITHOUT_HEADER_CONTENT).json()).isEqualTo(JSON_WITHOUT_HEADER_CONTENT);
    }

    @Test
    void messageContentDeletionEventShouldBeWellDeserialized() {
        assertThat(EVENT_SERIALIZER.fromJson(JSON).get()).isEqualTo(EVENT);
        assertThat(EVENT_SERIALIZER.fromJson(JSON_WITHOUT_HEADER_CONTENT).get()).isEqualTo(EVENT_WITHOUT_HEADER_CONTENT);
    }

    @Test
    void messageContentDeletionEventWithMailboxPathShouldBeWellSerialized() {
        assertThatJson(EVENT_SERIALIZER.toJson(EVENT_WITH_MAILBOX_PATH).json()).isEqualTo(JSON_WITH_MAILBOX_PATH);
    }

    @Test
    void messageContentDeletionEventWithMailboxPathShouldBeWellDeserialized() {
        assertThat(EVENT_SERIALIZER.fromJson(JSON_WITH_MAILBOX_PATH).get()).isEqualTo(EVENT_WITH_MAILBOX_PATH);
    }

    @Test
    void messageContentDeletionEventWithDeferredBlobDeletionShouldBeWellSerialized() {
        assertThatJson(EVENT_SERIALIZER.toJson(EVENT_WITH_DEFERRED_BLOB_DELETION).json()).isEqualTo(JSON_WITH_DEFERRED_BLOB_DELETION);
    }

    @Test
    void messageContentDeletionEventWithDeferredBlobDeletionShouldBeWellDeserialized() {
        assertThat(EVENT_SERIALIZER.fromJson(JSON_WITH_DEFERRED_BLOB_DELETION).get()).isEqualTo(EVENT_WITH_DEFERRED_BLOB_DELETION);
    }

    @Test
    void messageContentDeletionEventWithoutDeferredBlobDeletionShouldNotDeferBlobDeletion() {
        MessageContentDeletionEvent event = (MessageContentDeletionEvent) EVENT_SERIALIZER.fromJson(JSON).get();

        assertThat(event.deferredBlobDeletion()).isFalse();
    }

    @Test
    void messageContentDeletionEventWithoutFlagsShouldBeWellDeserialized() {
        assertThat(EVENT_SERIALIZER.fromJson(JSON_WITHOUT_FLAGS).get())
            .isEqualTo(new MessageContentDeletionEvent(
                EVENT_ID,
                USERNAME,
                MAILBOX_ID,
                MAILBOX_ACL,
                MESSAGE_ID,
                SIZE,
                INTERNAL_DATE,
                new Flags(),
                HAS_ATTACHMENTS,
                HEADER_BLOB_ID,
                EMPTY_HEADER_CONTENT,
                BODY_BLOB_ID,
                Optional.empty()));
    }

    @Test
    void legacyMessageContentDeletionEventWithoutMailboxACLShouldBeWellDeserialized() {
        assertThat(EVENT_SERIALIZER.fromJson(LEGACY_JSON_WITHOUT_MAILBOX_ACL).get())
            .isEqualTo(new MessageContentDeletionEvent(
                EVENT_ID,
                USERNAME,
                MAILBOX_ID,
                MailboxACL.EMPTY,
                MESSAGE_ID,
                SIZE,
                INTERNAL_DATE,
                FLAGS,
                HAS_ATTACHMENTS,
                HEADER_BLOB_ID,
                HEADER_CONTENT,
                BODY_BLOB_ID,
                Optional.empty()));
    }

}
