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

package org.apache.james.lmtpserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.apache.james.core.MailAddress;
import org.apache.james.protocols.smtp.SMTPConfigurationImpl;
import org.apache.james.protocols.smtp.SMTPSession;
import org.junit.jupiter.api.Test;

class LMTPMailSizeEsmtpExtensionTest {
    @Test
    void anOversizedMessageShouldBeRefusedOncePerAcceptedRecipient() throws Exception {
        SMTPSession session = mock(SMTPSession.class);
        when(session.getConfiguration()).thenReturn(new SMTPConfigurationImpl());

        List<CharSequence> lines = new LMTPMailSizeEsmtpExtension()
            .quotaExceededReply(session, List.of(new MailAddress("bob@domain.tld"), new MailAddress("bob@domain.tld")))
            .getLines();

        assertThat(lines)
            .hasSize(2)
            .allSatisfy(line -> assertThat(line.toString()).startsWith("552 5.3.4"));
    }
}
