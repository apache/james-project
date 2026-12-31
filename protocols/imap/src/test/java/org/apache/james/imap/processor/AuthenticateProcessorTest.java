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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;

import org.apache.james.core.Username;
import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.message.response.ImapResponseMessage;
import org.apache.james.imap.api.message.response.StatusResponse;
import org.apache.james.imap.api.process.ImapLineHandler;
import org.apache.james.imap.api.process.ImapProcessor;
import org.apache.james.imap.encode.FakeImapSession;
import org.apache.james.imap.main.PathConverter;
import org.apache.james.imap.message.request.AuthenticateRequest;
import org.apache.james.imap.message.response.UnpooledStatusResponseFactory;
import org.apache.james.mailbox.Authenticator;
import org.apache.james.mailbox.Authorizator;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.SessionProvider;
import org.apache.james.mailbox.exception.ForbiddenDelegationException;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.UserDoesNotExistException;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.protocols.api.sasl.SaslAuthenticator;
import org.apache.james.protocols.api.sasl.SaslExchange;
import org.apache.james.protocols.api.sasl.SaslFailure;
import org.apache.james.protocols.api.sasl.SaslIdentity;
import org.apache.james.protocols.api.sasl.SaslInitialRequest;
import org.apache.james.protocols.api.sasl.SaslMechanism;
import org.apache.james.protocols.api.sasl.SaslStep;
import org.apache.james.protocols.sasl.JamesSaslAuthenticator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Mono;

class AuthenticateProcessorTest {
    private static final String BROKEN_MECHANISM = "BROKEN";
    private static final Username USER = Username.of("user@example.com");
    private static final SaslIdentity IDENTITY = new SaslIdentity(USER, USER);

    private static class TestSaslMechanism implements SaslMechanism {
        private final SaslExchange exchange;

        private TestSaslMechanism(SaslExchange exchange) {
            this.exchange = exchange;
        }

        @Override
        public String name() {
            return BROKEN_MECHANISM;
        }

        @Override
        public SaslExchange start(SaslInitialRequest request, SaslAuthenticator authenticator) {
            return exchange;
        }
    }

    private static class RecordingLineHandlerImapSession extends FakeImapSession {
        private ImapLineHandler lineHandler;
        private boolean throwOnPop;
        private int popCount;

        @Override
        public void pushLineHandler(ImapLineHandler lineHandler) {
            this.lineHandler = lineHandler;
        }

        @Override
        public void popLineHandler() {
            popCount++;
            if (throwOnPop) {
                throw new IllegalStateException("boom");
            }
            lineHandler = null;
        }
    }

    private static class ThrowingResponder implements ImapProcessor.Responder {
        @Override
        public void respond(ImapResponseMessage message) {
            throw new IllegalStateException("boom");
        }

        @Override
        public void flush() {
        }
    }

    private static class ThrowingFirstStepExchange implements SaslExchange {
        private boolean closed;

        @Override
        public SaslStep firstStep() {
            throw new IllegalArgumentException("boom");
        }

        @Override
        public SaslStep onResponse(byte[] clientResponse) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static class ThrowingContinuationExchange implements SaslExchange {
        private boolean closed;

        @Override
        public SaslStep firstStep() {
            return new SaslStep.Challenge(Optional.of(bytes("challenge")));
        }

        @Override
        public SaslStep onResponse(byte[] clientResponse) {
            throw new IllegalStateException("boom");
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static class SuccessDataExchange implements SaslExchange {
        private boolean closed;

        @Override
        public SaslStep firstStep() {
            return new SaslStep.Success(IDENTITY, Optional.of(bytes("server-data")));
        }

        @Override
        public SaslStep onResponse(byte[] clientResponse) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private final MailboxManager mailboxManager = mock(MailboxManager.class);
    private final AuthenticateProcessor testee = new AuthenticateProcessor(
        mailboxManager,
        new UnpooledStatusResponseFactory(),
        new RecordingMetricFactory(),
        PathConverter.Factory.DEFAULT,
        new JamesSaslAuthenticator(mock(Authenticator.class), mock(Authorizator.class)));

    @Test
    void delegationFailuresShouldAllGetTheSameAnswer() {
        Username target = Username.of("target@example.com");

        assertThat(answerTo(SaslFailure.userDoesNotExist(USER, target, "unknown")))
            .isEqualTo(answerTo(SaslFailure.delegationForbidden(USER, target, "forbidden")));
    }

    @Test
    void delegationsRefusedByTheMailboxManagerShouldAllGetTheSameAnswer() throws Exception {
        Username target = Username.of("target@example.com");

        assertThat(answerToDelegationFailingWith(target, new UserDoesNotExistException(target)))
            .isEqualTo(answerToDelegationFailingWith(target, new ForbiddenDelegationException(USER, target)))
            .isEqualTo("NO " + HumanReadableText.DELEGATION_FORBIDDEN.getDefaultValue());
    }

    private String answerToDelegationFailingWith(Username target, MailboxException failure) throws Exception {
        SessionProvider.AuthorizationStep authorizationStep = mock(SessionProvider.AuthorizationStep.class);
        when(authorizationStep.as(target)).thenThrow(failure);
        SessionProvider sessionProvider = mock(SessionProvider.class);
        when(sessionProvider.authenticate(USER)).thenReturn(authorizationStep);
        when(mailboxManager.withExtraAuthorizator(any())).thenReturn(sessionProvider);

        return answerTo(new SaslStep.Success(new SaslIdentity(USER, target), Optional.empty()));
    }

    private String answerTo(SaslFailure failure) {
        return answerTo(new SaslStep.Failure(failure));
    }

    private String answerTo(SaslStep step) {
        SaslExchange exchange = mock(SaslExchange.class);
        when(exchange.firstStep()).thenReturn(step);
        testee.configureSaslMechanisms(ImmutableList.of(new TestSaslMechanism(exchange)));
        ImapProcessor.Responder responder = mock(ImapProcessor.Responder.class);

        testee.processRequest(new AuthenticateRequest(BROKEN_MECHANISM, TAG), new FakeImapSession(), responder);

        ArgumentCaptor<ImapResponseMessage> captor = ArgumentCaptor.forClass(ImapResponseMessage.class);
        verify(responder).respond(captor.capture());
        StatusResponse response = (StatusResponse) captor.getValue();
        return response.getServerResponseType() + " " + response.getTextKey().getDefaultValue();
    }

    @Test
    void processRequestShouldCloseExchangeWhenFirstStepThrows() {
        // GIVEN a mechanism whose exchange fails while computing the first SASL step
        ThrowingFirstStepExchange exchange = new ThrowingFirstStepExchange();
        testee.configureSaslMechanisms(ImmutableList.of(new TestSaslMechanism(exchange)));

        // WHEN the processor handles the malformed exchange
        testee.processRequest(new AuthenticateRequest(BROKEN_MECHANISM, TAG), new FakeImapSession(), mock(ImapProcessor.Responder.class));

        // THEN it closes the exchange even though the terminal step handling was not reached
        assertThat(exchange.closed).isTrue();
    }

    @Test
    void processRequestShouldCloseExchangeWhenInitialChallengeWriteThrows() {
        // GIVEN a first challenge that fails while being written to the client
        ThrowingContinuationExchange exchange = new ThrowingContinuationExchange();
        testee.configureSaslMechanisms(ImmutableList.of(new TestSaslMechanism(exchange)));

        // WHEN the processor handles the initial challenge
        assertThatThrownBy(() -> testee.processRequest(new AuthenticateRequest(BROKEN_MECHANISM, TAG), new FakeImapSession(), new ThrowingResponder()))
            .isInstanceOf(IllegalStateException.class);

        // THEN it closes the exchange even though no continuation handler was installed
        assertThat(exchange.closed).isTrue();
    }

    @Test
    void processRequestShouldCloseExchangeWhenInitialSuccessDataWriteThrows() {
        // GIVEN a first successful SASL step with final server data that fails while being written to the client
        SuccessDataExchange exchange = new SuccessDataExchange();
        testee.configureSaslMechanisms(ImmutableList.of(new TestSaslMechanism(exchange)));

        // WHEN the processor handles the initial success data
        assertThatThrownBy(() -> testee.processRequest(new AuthenticateRequest(BROKEN_MECHANISM, TAG), new FakeImapSession(), new ThrowingResponder()))
            .isInstanceOf(IllegalStateException.class);

        // THEN it closes the exchange because terminal handling did not own it yet
        assertThat(exchange.closed).isTrue();
    }

    @Test
    void continuationShouldCloseExchangeWhenOnResponseThrows() {
        // GIVEN an active continuation whose mechanism fails unexpectedly while processing the client response
        ThrowingContinuationExchange exchange = new ThrowingContinuationExchange();
        RecordingLineHandlerImapSession session = new RecordingLineHandlerImapSession();
        testee.configureSaslMechanisms(ImmutableList.of(new TestSaslMechanism(exchange)));
        testee.processRequest(new AuthenticateRequest(BROKEN_MECHANISM, TAG), session, mock(ImapProcessor.Responder.class));
        ImapLineHandler lineHandler = session.lineHandler;
        assertThat(lineHandler).isNotNull();

        // WHEN the continuation line is processed
        assertThatThrownBy(() -> Mono.from(lineHandler.onLine(session, imapLine("response"))).block())
            .isInstanceOf(IllegalStateException.class);

        // THEN the active line handler is removed and the exchange is closed before rethrowing
        assertThat(session.popCount).isEqualTo(1);
        assertThat(exchange.closed).isTrue();
    }

    @Test
    void successDataAcknowledgementShouldCloseExchangeWhenPopLineHandlerThrows() {
        // GIVEN an active final server-data acknowledgement handler
        SuccessDataExchange exchange = new SuccessDataExchange();
        RecordingLineHandlerImapSession session = new RecordingLineHandlerImapSession();
        testee.configureSaslMechanisms(ImmutableList.of(new TestSaslMechanism(exchange)));
        testee.processRequest(new AuthenticateRequest(BROKEN_MECHANISM, TAG), session, mock(ImapProcessor.Responder.class));
        ImapLineHandler lineHandler = session.lineHandler;
        assertThat(lineHandler).isNotNull();
        session.throwOnPop = true;

        // WHEN the acknowledgement line reaches a failing line-handler cleanup
        assertThatThrownBy(() -> Mono.from(lineHandler.onLine(session, emptyLine())).block())
            .isInstanceOf(IllegalStateException.class);

        // THEN the exchange is still closed before the failure is rethrown
        assertThat(session.popCount).isEqualTo(1);
        assertThat(exchange.closed).isTrue();
    }

    @Test
    void successDataAcknowledgementShouldBeAnsweredNoWhenItFailsUnexpectedly() {
        // GIVEN an active final server-data acknowledgement handler
        RecordingLineHandlerImapSession session = new RecordingLineHandlerImapSession();
        testee.configureSaslMechanisms(ImmutableList.of(new TestSaslMechanism(new SuccessDataExchange())));
        ImapProcessor.Responder responder = mock(ImapProcessor.Responder.class);
        testee.processRequest(new AuthenticateRequest(BROKEN_MECHANISM, TAG), session, responder);
        ImapLineHandler lineHandler = session.lineHandler;
        session.throwOnPop = true;

        // WHEN processing the acknowledgement line fails
        assertThatThrownBy(() -> Mono.from(lineHandler.onLine(session, emptyLine())).block())
            .isInstanceOf(IllegalStateException.class);

        // THEN the client does not wait for the tagged response forever
        ArgumentCaptor<ImapResponseMessage> captor = ArgumentCaptor.forClass(ImapResponseMessage.class);
        InOrder inOrder = inOrder(responder);
        inOrder.verify(responder, times(2)).respond(captor.capture());
        inOrder.verify(responder).flush();
        assertThat(captor.getValue()).matches(StatusResponseTypeMatcher.NO_RESPONSE_MATCHER::matches);
    }

    @Test
    void continuationShouldAnswerBadWhenTheClientCancels() {
        // GIVEN an active continuation
        ThrowingContinuationExchange exchange = new ThrowingContinuationExchange();
        RecordingLineHandlerImapSession session = new RecordingLineHandlerImapSession();
        testee.configureSaslMechanisms(ImmutableList.of(new TestSaslMechanism(exchange)));
        ImapProcessor.Responder responder = mock(ImapProcessor.Responder.class);
        testee.processRequest(new AuthenticateRequest(BROKEN_MECHANISM, TAG), session, responder);
        ImapLineHandler lineHandler = session.lineHandler;

        // WHEN the client cancels the exchange
        Mono.from(lineHandler.onLine(session, "*\r\n".getBytes(StandardCharsets.US_ASCII))).block();

        // THEN the command is rejected with a tagged BAD (RFC 9051 section 6.2.2)
        ArgumentCaptor<ImapResponseMessage> captor = ArgumentCaptor.forClass(ImapResponseMessage.class);
        verify(responder, atLeastOnce()).respond(captor.capture());
        assertThat(captor.getValue()).matches(StatusResponseTypeMatcher.BAD_RESPONSE_MATCHER::matches);
        assertThat(exchange.closed).isTrue();
    }

    @Test
    void everyStepShouldAnswerThroughTheThreadSafeResponder() {
        // GIVEN an exchange with two challenges then success data
        SaslExchange exchange = mock(SaslExchange.class);
        when(exchange.firstStep()).thenReturn(new SaslStep.Challenge(Optional.of(bytes("challenge1"))));
        when(exchange.onResponse(any())).thenReturn(
            new SaslStep.Challenge(Optional.of(bytes("challenge2"))),
            new SaslStep.Success(IDENTITY, Optional.of(bytes("server-data"))));
        testee.configureSaslMechanisms(ImmutableList.of(new TestSaslMechanism(exchange)));
        ImapProcessor.Responder responder = mock(ImapProcessor.Responder.class);
        ImapProcessor.Responder threadSafeResponder = mock(ImapProcessor.Responder.class);
        RecordingLineHandlerImapSession session = new RecordingLineHandlerImapSession() {
            @Override
            public ImapProcessor.Responder threadSafe(ImapProcessor.Responder unsafeResponder) {
                return threadSafeResponder;
            }
        };

        // WHEN the client answers both challenges then cancels instead of acknowledging the success data
        testee.processRequest(new AuthenticateRequest(BROKEN_MECHANISM, TAG), session, responder);
        Mono.from(session.lineHandler.onLine(session, imapLine("response1"))).block();
        Mono.from(session.lineHandler.onLine(session, imapLine("response2"))).block();
        Mono.from(session.lineHandler.onLine(session, "*\r\n".getBytes(StandardCharsets.US_ASCII))).block();

        // THEN none of the four responses is composed concurrently with the end of the first step
        verify(threadSafeResponder, times(4)).respond(any());
        verifyNoInteractions(responder);
    }

    private static byte[] imapLine(String value) {
        return (Base64.getEncoder().encodeToString(bytes(value)) + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] emptyLine() {
        return "\r\n".getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
