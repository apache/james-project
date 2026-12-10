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

import static org.apache.james.imap.ImapFixture.TAG;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.List;

import org.apache.james.imap.api.message.response.ImapResponseMessage;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.process.ImapProcessor;
import org.apache.james.imap.encode.FakeImapSession;
import org.apache.james.imap.message.request.CompressRequest;
import org.apache.james.imap.message.response.UnpooledStatusResponseFactory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class CompressProcessorTest {
    private static class CompressCapableSession extends FakeImapSession {
        @Override
        public boolean isCompressionSupported() {
            return true;
        }

        @Override
        public boolean startCompression(Runnable runnable) {
            runnable.run();
            return true;
        }
    }

    @Test
    void compressShouldBeRejectedBeforeAuthentication() {
        // A COMPRESS pipelined behind LOGIN is decoded before the authentication: the processor checks the state
        CompressCapableSession session = new CompressCapableSession();
        ImapProcessor.Responder responder = mock(ImapProcessor.Responder.class);
        CompressProcessor processor = new CompressProcessor(new UnpooledStatusResponseFactory());

        processor.processReactive(new CompressRequest(TAG, "DEFLATE"), responder, session).block();

        ArgumentCaptor<ImapResponseMessage> responses = ArgumentCaptor.forClass(ImapResponseMessage.class);
        verify(responder).respond(responses.capture());
        assertThat(((StatusResponse) responses.getValue()).getServerResponseType()).isEqualTo(StatusResponse.Type.NO);
        assertThat(session.getAttribute("COMPRESSED")).isNull();
    }

    @Test
    void compressShouldBeAnsweredWhenTheSessionCanNotStartCompression() {
        CompressCapableSession session = new CompressCapableSession() {
            @Override
            public boolean startCompression(Runnable runnable) {
                return false;
            }
        };
        session.authenticated();
        ImapProcessor.Responder responder = mock(ImapProcessor.Responder.class);
        CompressProcessor processor = new CompressProcessor(new UnpooledStatusResponseFactory());

        processor.processReactive(new CompressRequest(TAG, "DEFLATE"), responder, session).block();

        ArgumentCaptor<ImapResponseMessage> responses = ArgumentCaptor.forClass(ImapResponseMessage.class);
        verify(responder).respond(responses.capture());
        assertThat(((StatusResponse) responses.getValue()).getServerResponseType()).isEqualTo(StatusResponse.Type.NO);
        assertThat(session.getAttribute("COMPRESSED")).isNull();
    }

    @Test
    void secondCompressShouldBeAnsweredWithCompressionActiveCode() {
        CompressCapableSession session = new CompressCapableSession();
        session.authenticated();
        ImapProcessor.Responder responder = mock(ImapProcessor.Responder.class);
        CompressProcessor processor = new CompressProcessor(new UnpooledStatusResponseFactory());

        processor.processReactive(new CompressRequest(TAG, "DEFLATE"), responder, session).block();
        processor.processReactive(new CompressRequest(TAG, "DEFLATE"), responder, session).block();

        ArgumentCaptor<ImapResponseMessage> responses = ArgumentCaptor.forClass(ImapResponseMessage.class);
        verify(responder, times(2)).respond(responses.capture());
        List<ImapResponseMessage> values = responses.getAllValues();
        StatusResponse second = (StatusResponse) values.get(1);
        assertThat(((StatusResponse) values.get(0)).getServerResponseType()).isEqualTo(StatusResponse.Type.OK);
        assertThat(second.getServerResponseType()).isEqualTo(StatusResponse.Type.NO);
        assertThat(second.getResponseCode()).isEqualTo(StatusResponse.ResponseCode.compressionActive());
    }
}
