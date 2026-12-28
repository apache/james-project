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

package org.apache.james.imap.processor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

import org.apache.james.core.Username;
import org.apache.james.imap.api.ImapConstants;
import org.apache.james.imap.api.Tag;
import org.apache.james.imap.api.message.Capability;
import org.apache.james.imap.api.message.response.StatusResponseFactory;
import org.apache.james.imap.api.process.SelectedMailbox;
import org.apache.james.imap.decode.main.OutputStreamImapResponseWriter;
import org.apache.james.imap.encode.FakeImapSession;
import org.apache.james.imap.encode.base.ImapResponseComposerImpl;
import org.apache.james.imap.encode.main.DefaultImapEncoderFactory;
import org.apache.james.imap.encode.main.DefaultLocalizer;
import org.apache.james.imap.main.PathConverter;
import org.apache.james.imap.main.ResponseEncoder;
import org.apache.james.imap.message.request.EnableRequest;
import org.apache.james.imap.message.response.UnpooledStatusResponseFactory;
import org.apache.james.mailbox.MailboxCounterCorrector;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.MessageManager.MailboxMetaData;
import org.apache.james.mailbox.ModSeq;
import org.apache.james.mailbox.inmemory.InMemoryMailboxManager;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Uninterruptibles;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

class EnableProcessorTest {
    private static final Username BOB = Username.of("bob");
    private static final Duration OVERLAP_TIMEOUT = Duration.ofMillis(500);

    private EnableProcessor testee;
    private FakeImapSession session;
    private MailboxMetaData metaData;

    @BeforeEach
    void setUp() throws Exception {
        InMemoryIntegrationResources integrationResources = InMemoryIntegrationResources.defaultResources();
        InMemoryMailboxManager mailboxManager = integrationResources.getMailboxManager();
        StatusResponseFactory statusResponseFactory = new UnpooledStatusResponseFactory();
        RecordingMetricFactory metricFactory = new RecordingMetricFactory();

        // As in production, both SELECT and EXAMINE permit to enable CONDSTORE and QRESYNC
        SelectProcessor selectProcessor = new SelectProcessor(mailboxManager, integrationResources.getEventBus(), statusResponseFactory,
            metricFactory, PathConverter.Factory.DEFAULT, MailboxCounterCorrector.DEFAULT);
        ExamineProcessor examineProcessor = new ExamineProcessor(mailboxManager, integrationResources.getEventBus(), statusResponseFactory,
            metricFactory, PathConverter.Factory.DEFAULT, MailboxCounterCorrector.DEFAULT);
        CapabilityProcessor capabilityProcessor = new CapabilityProcessor(mailboxManager, statusResponseFactory, metricFactory);
        capabilityProcessor.addProcessor(selectProcessor);
        capabilityProcessor.addProcessor(examineProcessor);
        testee = new EnableProcessor(mailboxManager, statusResponseFactory, ImmutableList.of(examineProcessor, selectProcessor),
            metricFactory, capabilityProcessor);

        session = new FakeImapSession();
        session.authenticated();
        session.setMailboxSession(mailboxManager.createSystemSession(BOB));
        metaData = metaDataWaitingForASecondReader();
        session.selected(selectedMailbox(metaData)).block();
    }

    /**
     * Reading the highest mod-sequence waits for a second reader, or for the timeout: two concurrent enable calls always overlap.
     */
    private MailboxMetaData metaDataWaitingForASecondReader() {
        CountDownLatch readers = new CountDownLatch(2);
        MailboxMetaData metaData = mock(MailboxMetaData.class);
        when(metaData.getHighestModSeq()).thenAnswer(invocation -> {
            readers.countDown();
            Uninterruptibles.awaitUninterruptibly(readers, OVERLAP_TIMEOUT);
            return ModSeq.of(42);
        });
        return metaData;
    }

    private SelectedMailbox selectedMailbox(MailboxMetaData metaData) throws Exception {
        MessageManager mailbox = mock(MessageManager.class);
        when(mailbox.getMetaDataReactive(any(), any(), any()))
            .thenReturn(Mono.just(metaData).subscribeOn(Schedulers.boundedElastic()));
        SelectedMailbox selectedMailbox = mock(SelectedMailbox.class);
        when(selectedMailbox.messageManager()).thenReturn(Mono.just(mailbox));
        return selectedMailbox;
    }

    static Stream<Arguments> enableShouldReturnHighestModSeqOnceWhenMailboxSelected() {
        return Stream.of(
            Arguments.of(ImmutableList.of(ImapConstants.SUPPORTS_CONDSTORE), "CONDSTORE"),
            Arguments.of(ImmutableList.of(ImapConstants.SUPPORTS_QRESYNC), "QRESYNC"),
            Arguments.of(ImmutableList.of(ImapConstants.SUPPORTS_CONDSTORE, ImapConstants.SUPPORTS_QRESYNC), "CONDSTORE QRESYNC"),
            Arguments.of(ImmutableList.of(ImapConstants.SUPPORTS_QRESYNC, ImapConstants.SUPPORTS_CONDSTORE), "QRESYNC CONDSTORE"));
    }

    @ParameterizedTest
    @MethodSource
    void enableShouldReturnHighestModSeqOnceWhenMailboxSelected(List<Capability> capabilities, String enabled) {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();

        ResponseEncoder responder = new ResponseEncoder(
            new DefaultImapEncoderFactory(new DefaultLocalizer(), true).buildImapEncoder(),
            new ImapResponseComposerImpl(new OutputStreamImapResponseWriter(outputStream)));

        testee.processReactive(new EnableRequest(new Tag("AA"), capabilities), responder, session).block();
        responder.flush();

        assertThat(outputStream.toString(StandardCharsets.US_ASCII))
            .isEqualTo("* OK [HIGHESTMODSEQ 42] Highest\r\n" +
                "* ENABLED " + enabled + "\r\n" +
                "AA OK ENABLE completed.\r\n");
        // A second response could also be written after the tagged one
        verify(metaData, times(1)).getHighestModSeq();
    }
}
