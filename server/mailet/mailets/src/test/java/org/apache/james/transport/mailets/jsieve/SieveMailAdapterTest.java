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
package org.apache.james.transport.mailets.jsieve;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;

import java.time.ZonedDateTime;

import org.apache.james.util.MimeMessageUtil;
import org.apache.jsieve.mail.MailAdapter;
import org.apache.mailet.Mail;
import org.apache.mailet.base.MailAddressFixture;
import org.apache.mailet.base.test.FakeMail;
import org.apache.mailet.base.test.FakeMailContext;
import org.junit.jupiter.api.Test;

class SieveMailAdapterTest {
    @Test
    void anInvalidFieldShouldNotHideTheAddressesOfTheOtherOnes() throws Exception {
        Mail mail = FakeMail.from(MimeMessageUtil.mimeMessageFromString(
            "From: spammer@spam.example\r\nFrom: [x] <a@b>\r\n\r\nbody\r\n"));
        SieveMailAdapter testee = new SieveMailAdapter(mail, FakeMailContext.defaultContext(), mock(ActionDispatcher.class), mock(Poster.class),
            ZonedDateTime.now(), ZonedDateTime.now(), MailAddressFixture.ANY_AT_JAMES);

        assertThat(testee.parseAddresses("From"))
            .extracting(MailAdapter.Address::getLocalPart, MailAdapter.Address::getDomain)
            .contains(tuple("spammer", "spam.example"));
    }
}
