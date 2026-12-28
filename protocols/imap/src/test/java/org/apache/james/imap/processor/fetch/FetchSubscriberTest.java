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

package org.apache.james.imap.processor.fetch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicLong;

import org.apache.james.core.Username;
import org.apache.james.imap.api.process.ImapProcessor;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.message.response.FetchResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;

class FetchSubscriberTest {
    private static final FetchResponse MESSAGE = mock(FetchResponse.class);

    private ImapSession session;
    private AtomicLong requested;
    private FetchProcessor.FetchSubscriber testee;

    @BeforeEach
    void setUp() {
        session = mock(ImapSession.class);
        when(session.getUserName()).thenReturn(Username.of("bob"));
        requested = new AtomicLong();
        testee = new FetchProcessor.FetchSubscriber(session, mock(ImapProcessor.Responder.class));
        testee.onSubscribe(new Subscription() {
            @Override
            public void request(long n) {
                requested.addAndGet(n);
            }

            @Override
            public void cancel() {
            }
        });
        requested.set(0);
    }

    @Test
    void onNextShouldWaitForTheCallbackWhenBackpressureIsNeeded() {
        when(session.backpressureNeeded(any())).thenReturn(true);

        testee.onNext(MESSAGE);

        assertThat(requested).hasValue(0);
    }

    @Test
    void onNextShouldRequestASingleMessageWhenTheCallbackIsCalledAndBackpressureIsNotNeeded() {
        // The event loop calls the callback while the worker thread sees by itself that the channel is writable again
        when(session.backpressureNeeded(any())).thenAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return false;
        });

        testee.onNext(MESSAGE);

        assertThat(requested).hasValue(1);
    }

    @Test
    void onNextShouldRequestASingleMessageWhenTheCallbackIsCalledTwice() {
        when(session.backpressureNeeded(any())).thenAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            invocation.<Runnable>getArgument(0).run();
            return true;
        });

        testee.onNext(MESSAGE);

        assertThat(requested).hasValue(1);
    }
}
