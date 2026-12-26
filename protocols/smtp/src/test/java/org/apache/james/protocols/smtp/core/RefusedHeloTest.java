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

package org.apache.james.protocols.smtp.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.util.stream.Stream;

import org.apache.james.core.MaybeSender;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.protocols.api.BaseRequest;
import org.apache.james.protocols.api.ProtocolSession.State;
import org.apache.james.protocols.smtp.SMTPConfigurationImpl;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.SMTPSessionImpl;
import org.apache.james.protocols.smtp.core.esmtp.EhloCmdHandler;
import org.apache.james.protocols.smtp.hook.HeloHook;
import org.apache.james.protocols.smtp.hook.HookResult;
import org.apache.james.protocols.smtp.hook.HookReturnCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.common.collect.ImmutableList;

class RefusedHeloTest {
    private static final HeloHook DENY_REFUSED_HOST = (session, helo) -> {
        if (helo.equals("refused.org")) {
            return HookResult.builder()
                .hookReturnCode(HookReturnCode.deny())
                .build();
        }
        return HookResult.DECLINED;
    };

    private SMTPSession session;

    @BeforeEach
    void setUp() {
        session = new SMTPSessionImpl(null, new SMTPConfigurationImpl()) {
            @Override
            public InetSocketAddress getRemoteAddress() {
                return new InetSocketAddress("127.0.0.1", 25);
            }
        };
    }

    static Stream<Arguments> handlers() {
        return Stream.of(
            Arguments.of("HELO", new HeloCmdHandler(new RecordingMetricFactory())),
            Arguments.of("EHLO", new EhloCmdHandler(new RecordingMetricFactory())));
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void nameRefusedByAHookShouldNotReplaceTheAcceptedOne(String command, AbstractHookableCmdHandler<HeloHook> handler) {
        handler.wireExtensions(HeloHook.class, ImmutableList.of(DENY_REFUSED_HOST));

        assertThat(handler.onCommand(session, new BaseRequest(command, "accepted.org")).getRetCode()).isEqualTo("250");
        assertThat(handler.onCommand(session, new BaseRequest(command, "refused.org")).getRetCode()).isEqualTo("554");

        assertThat(session.getAttachment(SMTPSession.CURRENT_HELO_NAME, State.Connection)).contains("accepted.org");
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void refusedCommandShouldNotAlterTheTransaction(String command, AbstractHookableCmdHandler<HeloHook> handler) {
        handler.wireExtensions(HeloHook.class, ImmutableList.of(DENY_REFUSED_HOST));
        session.setAttachment(SMTPSession.SENDER, MaybeSender.nullSender(), State.Transaction);

        assertThat(handler.onCommand(session, new BaseRequest(command, "refused.org")).getRetCode()).isEqualTo("554");
        assertThat(handler.onCommand(session, new BaseRequest(command, "in valid")).getRetCode()).isEqualTo("501");
        assertThat(session.getAttachment(SMTPSession.SENDER, State.Transaction)).isPresent();

        assertThat(handler.onCommand(session, new BaseRequest(command, "accepted.org")).getRetCode()).isEqualTo("250");
        assertThat(session.getAttachment(SMTPSession.SENDER, State.Transaction)).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("handlers")
    void nameRefusedByAHookShouldNotBeStored(String command, AbstractHookableCmdHandler<HeloHook> handler) {
        handler.wireExtensions(HeloHook.class, ImmutableList.of(DENY_REFUSED_HOST));

        assertThat(handler.onCommand(session, new BaseRequest(command, "refused.org")).getRetCode()).isEqualTo("554");

        assertThat(session.getAttachment(SMTPSession.CURRENT_HELO_NAME, State.Connection)).isEmpty();
    }
}
