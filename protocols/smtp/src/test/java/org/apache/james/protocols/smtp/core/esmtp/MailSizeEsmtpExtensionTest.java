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

package org.apache.james.protocols.smtp.core.esmtp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import org.apache.james.protocols.api.Response;
import org.apache.james.protocols.smtp.SMTPConfiguration;
import org.apache.james.protocols.smtp.SMTPConfigurationImpl;
import org.apache.james.protocols.smtp.SMTPResponse;
import org.apache.james.protocols.smtp.SMTPRetCode;
import org.apache.james.protocols.smtp.utils.BaseFakeSMTPSession;
import org.junit.jupiter.api.Test;

class MailSizeEsmtpExtensionTest {
    private static final long FOUR_GIB = 4L * 1024 * 1024 * 1024;

    private static BaseFakeSMTPSession failedSession() {
        BaseFakeSMTPSession session = new BaseFakeSMTPSession() {
            @Override
            public SMTPConfiguration getConfiguration() {
                return new SMTPConfigurationImpl();
            }

            @Override
            public <T> Optional<T> getAttachment(AttachmentKey<T> key, State state) {
                return Optional.empty();
            }
        };
        session.setMessageFailed(true);
        return session;
    }

    @Test
    void theMessageSizeShouldNotWrapAroundPastTwoGiB() {
        BaseFakeSMTPSession session = new BaseFakeSMTPSession() {
            @Override
            public SMTPConfiguration getConfiguration() {
                return new SMTPConfigurationImpl() {
                    @Override
                    public long getMaxMessageSize() {
                        return 100;
                    }
                };
            }
        };
        // As int, 4 GiB is 0: the next line would look like the first bytes of the message
        session.setCurrentMessageSize(FOUR_GIB);

        new MailSizeEsmtpExtension().onLine(session, "line\r\n".getBytes(StandardCharsets.US_ASCII), (s, line) -> null);

        assertThat(session.messageFailed()).isTrue();
        assertThat(session.currentMessageSize()).isEqualTo(FOUR_GIB + 6);
    }

    @Test
    void thePermanentRefusalOfTheDownstreamHandlerShouldBeKept() {
        BaseFakeSMTPSession session = failedSession();
        Response downstream = new SMTPResponse(SMTPRetCode.QUOTA_EXCEEDED, "5.3.4 one reply per recipient");

        Response response = new MailSizeEsmtpExtension().onLine(session, ".\r\n".getBytes(StandardCharsets.US_ASCII), (s, line) -> downstream);

        assertThat(response).isSameAs(downstream);
    }

    @Test
    void aTemporaryFailureOfTheDownstreamHandlerShouldBeAnsweredAsOversized() {
        BaseFakeSMTPSession session = failedSession();
        Response downstream = new SMTPResponse(SMTPRetCode.LOCAL_ERROR, "4.0.0 temporary failure");

        Response response = new MailSizeEsmtpExtension().onLine(session, ".\r\n".getBytes(StandardCharsets.US_ASCII), (s, line) -> downstream);

        assertThat(response.getRetCode()).isEqualTo(SMTPRetCode.QUOTA_EXCEEDED);
    }
}
