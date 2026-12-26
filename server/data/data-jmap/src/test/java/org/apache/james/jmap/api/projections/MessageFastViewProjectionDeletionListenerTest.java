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

package org.apache.james.jmap.api.projections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import jakarta.mail.Flags;

import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.SessionProvider;
import org.apache.james.mailbox.events.MailboxEvents.MessageContentDeletionEvent;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.TestId;
import org.apache.james.mailbox.model.TestMessageId;
import org.apache.james.mailbox.store.MailboxSessionMapperFactory;
import org.apache.james.mailbox.store.mail.MessageIdMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class MessageFastViewProjectionDeletionListenerTest {
    private static final Username BOB = Username.of("bob@domain.tld");
    private static final TestMessageId MESSAGE_ID = TestMessageId.of(42);

    private MessageFastViewProjection messageFastViewProjection;
    private MessageIdMapper messageIdMapper;
    private MessageFastViewProjectionDeletionListener testee;

    @BeforeEach
    void setUp() {
        messageFastViewProjection = mock(MessageFastViewProjection.class);
        when(messageFastViewProjection.delete(any())).thenReturn(Mono.empty());

        messageIdMapper = mock(MessageIdMapper.class);
        when(messageIdMapper.findMailboxesReactive(MESSAGE_ID)).thenReturn(Flux.empty());
        MailboxSessionMapperFactory mapperFactory = mock(MailboxSessionMapperFactory.class);
        when(mapperFactory.getMessageIdMapper(any())).thenReturn(messageIdMapper);
        SessionProvider sessionProvider = mock(SessionProvider.class);
        when(sessionProvider.createSystemSession(any())).thenReturn(mock(MailboxSession.class));

        testee = new MessageFastViewProjectionDeletionListener(messageFastViewProjection, sessionProvider, mapperFactory);
    }

    @Test
    void previewOfAnUnreferencedMessageShouldBeDeletedByTheFirstContentDeletionEvent() {
        Mono.from(testee.reactiveEvent(contentDeletionEvent(true))).block();

        verify(messageFastViewProjection, times(1)).delete(MESSAGE_ID);
    }

    @Test
    void previewOfAnUnreferencedMessageShouldBeDeletedOnceWhenBothContentDeletionEventsAreHandled() {
        Mono.from(testee.reactiveEvent(contentDeletionEvent(true))).block();
        Mono.from(testee.reactiveEvent(contentDeletionEvent(false))).block();

        verify(messageFastViewProjection, times(1)).delete(MESSAGE_ID);
    }

    @Test
    void previewOfAStillReferencedMessageShouldBeKept() {
        when(messageIdMapper.findMailboxesReactive(MESSAGE_ID)).thenReturn(Flux.just(TestId.of(36)));

        Mono.from(testee.reactiveEvent(contentDeletionEvent(true))).block();

        verify(messageFastViewProjection, never()).delete(any());
    }

    private MessageContentDeletionEvent contentDeletionEvent(boolean hasAdditionalReferences) {
        return new MessageContentDeletionEvent(Event.EventId.random(), BOB, TestId.of(18), MailboxACL.EMPTY, MESSAGE_ID,
            1024, Instant.parse("2026-12-22T08:00:00Z"), new Flags(), false,
            Optional.of("header-blob"), Optional.empty(), "body-blob", Optional.empty(), hasAdditionalReferences);
    }
}
