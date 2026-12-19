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

package org.apache.james.protocols.pop3.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.protocols.api.ProtocolSession.State;
import org.apache.james.protocols.api.Request;
import org.apache.james.protocols.api.Response;
import org.apache.james.protocols.api.handler.CommandHandler;
import org.apache.james.protocols.pop3.POP3Session;
import org.apache.james.protocols.pop3.mailbox.Mailbox;
import org.apache.james.protocols.pop3.mailbox.MessageMetaData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DeletedMessagesTest {
    private static final List<MessageMetaData> MESSAGES = List.of(
        new MessageMetaData("10", 1),
        new MessageMetaData("20", 2),
        new MessageMetaData("30", 4),
        new MessageMetaData("40", 8));

    private final RecordingMetricFactory metricFactory = new RecordingMetricFactory();
    private final AtomicReference<Set<String>> deletedUids = new AtomicReference<>();
    private POP3Session session;
    private Mailbox mailbox;

    @BeforeEach
    void setUp() throws Exception {
        mailbox = mock(Mailbox.class);
        when(mailbox.getIdentifier()).thenReturn("id");
        when(mailbox.getMessages()).thenReturn(MESSAGES);

        session = mock(POP3Session.class);
        when(session.getHandlerState()).thenReturn(POP3Session.TRANSACTION);
        when(session.getUserMailbox()).thenReturn(mailbox);
        when(session.getAttachment(POP3Session.UID_LIST, State.Transaction)).thenReturn(Optional.of(MESSAGES));
        when(session.getAttachment(POP3Session.DELETED_UID_LIST, State.Transaction))
            .thenAnswer(invocation -> Optional.ofNullable(deletedUids.get()));
        doAnswer(invocation -> Optional.ofNullable(deletedUids.getAndSet(invocation.getArgument(1))))
            .when(session).setAttachment(eq(POP3Session.DELETED_UID_LIST), any(), eq(State.Transaction));

        assertThat(dele("3")).containsExactly("+OK Message deleted");
        assertThat(dele("1")).containsExactly("+OK Message deleted");
    }

    @Test
    void statShouldNotCountDeletedMessages() {
        assertThat(execute(new StatCmdHandler(metricFactory), null)).containsExactly("+OK 2 10");
    }

    @Test
    void listShouldKeepTheNumbersOfTheOtherMessages() {
        assertThat(execute(new ListCmdHandler(metricFactory), null)).containsExactly("+OK 2 10", "2 2", "4 8", ".");
    }

    @Test
    void uidlShouldKeepTheNumbersOfTheOtherMessages() {
        assertThat(execute(new UidlCmdHandler(metricFactory), null))
            .containsExactly("+OK unique-id listing follows", "2 20", "4 40", ".");
    }

    @Test
    void commandsOnADeletedMessageShouldBeRefused() {
        String alreadyDeleted = "-ERR Message (3) already deleted.";

        assertThat(dele("3")).containsExactly(alreadyDeleted);
        assertThat(execute(new ListCmdHandler(metricFactory), "3")).containsExactly(alreadyDeleted);
        assertThat(execute(new UidlCmdHandler(metricFactory), "3")).containsExactly(alreadyDeleted);
        assertThat(execute(new RetrCmdHandler(metricFactory), "3")).containsExactly(alreadyDeleted);
        assertThat(execute(new TopCmdHandler(metricFactory), "3 1")).containsExactly(alreadyDeleted);
    }

    @Test
    void rsetShouldRestoreDeletedMessages() {
        execute(new RsetCmdHandler(metricFactory), null);

        assertThat(execute(new StatCmdHandler(metricFactory), null)).containsExactly("+OK 4 15");
        assertThat(dele("3")).containsExactly("+OK Message deleted");
    }

    @Test
    void quitShouldRemoveMessagesInTheOrderOfTheirDeletion() throws IOException {
        dele("4");

        execute(new QuitCmdHandler(metricFactory), null);

        verify(mailbox).remove("30", "10", "40");
    }

    private List<CharSequence> dele(String argument) {
        return execute(new DeleCmdHandler(metricFactory), argument);
    }

    private List<CharSequence> execute(CommandHandler<POP3Session> handler, String argument) {
        Request request = mock(Request.class);
        when(request.getArgument()).thenReturn(argument);
        Response response = handler.onCommand(session, request);
        return response.getLines();
    }
}
