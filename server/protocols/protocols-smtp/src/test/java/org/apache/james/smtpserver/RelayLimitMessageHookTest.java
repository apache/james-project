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

package org.apache.james.smtpserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import org.apache.commons.configuration2.BaseHierarchicalConfiguration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.james.core.builder.MimeMessageBuilder;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.hook.HookResult;
import org.apache.james.protocols.smtp.hook.HookReturnCode;
import org.apache.mailet.Mail;
import org.apache.mailet.base.test.FakeMail;
import org.junit.jupiter.api.Test;

class RelayLimitMessageHookTest {
    private static Mail mailWithReceivedHeaders(int count) throws Exception {
        MimeMessageBuilder message = MimeMessageBuilder.mimeMessageBuilder()
            .setSubject("test")
            .setText("body");
        for (int i = 0; i < count; i++) {
            message.addHeader("Received", "from relay" + i + ".domain.tld by mx.domain.tld");
        }
        return FakeMail.builder()
            .name("mail")
            .mimeMessage(message)
            .build();
    }

    private static RelayLimitMessageHook hook(int limit) throws ConfigurationException {
        BaseHierarchicalConfiguration configuration = new BaseHierarchicalConfiguration();
        configuration.addProperty("limit", limit);
        RelayLimitMessageHook hook = new RelayLimitMessageHook();
        hook.init(configuration);
        return hook;
    }

    @Test
    void mailBelowTheLimitShouldBeAccepted() throws Exception {
        HookResult result = hook(3).onMessage(mock(SMTPSession.class), mailWithReceivedHeaders(2));

        assertThat(result.getResult()).isEqualTo(HookReturnCode.declined());
    }

    @Test
    void mailReachingTheLimitShouldBeRefused() throws Exception {
        HookResult result = hook(3).onMessage(mock(SMTPSession.class), mailWithReceivedHeaders(3));

        assertThat(result.getResult()).isEqualTo(HookReturnCode.deny());
        assertThat(result.getSmtpRetCode()).isEqualTo("554");
        assertThat(result.getSmtpDescription()).startsWith("5.4.6");
    }

    @Test
    void defaultLimitShouldBeThirty() throws Exception {
        RelayLimitMessageHook hook = new RelayLimitMessageHook();
        hook.init(new BaseHierarchicalConfiguration());

        assertThat(hook.onMessage(mock(SMTPSession.class), mailWithReceivedHeaders(29)).getResult())
            .isEqualTo(HookReturnCode.declined());
        assertThat(hook.onMessage(mock(SMTPSession.class), mailWithReceivedHeaders(30)).getResult())
            .isEqualTo(HookReturnCode.deny());
    }

    @Test
    void nonPositiveLimitShouldBeRejected() {
        assertThatThrownBy(() -> hook(0))
            .isInstanceOf(ConfigurationException.class);
    }
}
