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

package org.apache.james.imap.encode;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.apache.james.imap.encode.base.ByteImapResponseWriter;
import org.apache.james.imap.encode.base.ImapResponseComposerImpl;
import org.apache.james.imap.message.MailboxName;
import org.apache.james.imap.message.response.MyRightsResponse;
import org.apache.james.mailbox.model.MailboxACL;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MyRightsResponseEncoderTest {
    @ParameterizedTest
    @CsvSource({
        "INBOX, INBOX",
        "Où, O&APk-",
        "R&D, R&-D"
    })
    void mailboxNameShouldBeModifiedUtf7WithoutUtf8Accept(String mailboxName, String encodedName) throws Exception {
        assertThat(encode(mailboxName, false))
            .isEqualTo("* MYRIGHTS \"" + encodedName + "\" \"lr\"\r\n");
    }

    @ParameterizedTest
    @CsvSource({"INBOX", "Où", "R&D"})
    void mailboxNameShouldBeUtf8WithUtf8Accept(String mailboxName) throws Exception {
        assertThat(encode(mailboxName, true))
            .isEqualTo("* MYRIGHTS \"" + mailboxName + "\" \"lr\"\r\n");
    }

    private String encode(String mailboxName, boolean utf8Accepted) throws Exception {
        ByteImapResponseWriter writer = new ByteImapResponseWriter();
        ImapResponseComposerImpl composer = new ImapResponseComposerImpl(writer).setUtf8Accepted(utf8Accepted);
        MyRightsResponse response = new MyRightsResponse(new MailboxName(mailboxName),
            MailboxACL.Rfc4314Rights.fromSerializedRfc4314Rights("lr"));

        new MyRightsResponseEncoder().encode(response, composer);
        composer.flush();

        return new String(writer.getBytes(), StandardCharsets.UTF_8);
    }
}
