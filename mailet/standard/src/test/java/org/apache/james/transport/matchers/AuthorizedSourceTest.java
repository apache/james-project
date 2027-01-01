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

package org.apache.james.transport.matchers;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collection;

import org.apache.james.core.MailAddress;
import org.apache.mailet.Attribute;
import org.apache.mailet.AttributeValue;
import org.apache.mailet.Mail;
import org.apache.mailet.base.MailAddressFixture;
import org.apache.mailet.base.test.FakeMail;
import org.apache.mailet.base.test.FakeMailContext;
import org.apache.mailet.base.test.FakeMatcherConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class AuthorizedSourceTest {

    private AuthorizedSource testee;

    @BeforeEach
    public void setUp() throws Exception {
        testee = new AuthorizedSource();
        testee.init(FakeMatcherConfig.builder()
            .matcherName("matcherName")
            .mailetContext(FakeMailContext.defaultContext())
            .build());
    }

    @Test
    public void matchShouldReturnRecipientWhenUserIsAuthenticatedViaSMTP() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .attribute(new Attribute(Mail.SMTP_AUTH_USER, AttributeValue.of(MailAddressFixture.ANY_AT_JAMES.asString())))
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).containsExactly(MailAddressFixture.ANY_AT_JAMES);
    }

    @Test
    public void matchShouldReturnRecipientWhenUserIsAuthenticatedViaJMAP() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .attribute(new Attribute(Mail.JMAP_AUTH_USER, AttributeValue.of(MailAddressFixture.ANY_AT_JAMES.asString())))
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).containsExactly(MailAddressFixture.ANY_AT_JAMES);
    }

    @Test
    public void matchShouldReturnRecipientWhenMailetAttributeIsTrue() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .attribute(Mail.SENT_BY_MAILET_ATTRIBUTE)
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).containsExactly(MailAddressFixture.ANY_AT_JAMES);
    }

    @Test
    public void matchShouldReturnEmptyCollectionWhenMailetAttributeIsFalse() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .attribute(new Attribute(Mail.SENT_BY_MAILET_ATTRIBUTE.getName(), AttributeValue.of(false)))
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).isEmpty();
    }

    @Test
    public void matchShouldReturnRecipientWhenWebAdminAttributeIsTrue() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .attribute(Mail.SENT_BY_WEBADMIN_ATTRIBUTE)
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).containsExactly(MailAddressFixture.ANY_AT_JAMES);
    }

    @Test
    public void matchShouldReturnEmptyCollectionWhenWebAdminAttributeIsFalse() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .attribute(new Attribute(Mail.SENT_BY_WEBADMIN_ATTRIBUTE.getName(), AttributeValue.of(false)))
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).isEmpty();
    }

    @Test
    public void matchShouldReturnRecipientWhenClientIPIsAuthorized() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .attribute(Mail.SMTP_RELAY_ALLOWED_ATTRIBUTE)
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).containsExactly(MailAddressFixture.ANY_AT_JAMES);
    }

    @Test
    public void matchShouldReturnEmptyCollectionWhenClientIPIsUnauthorized() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .attribute(new Attribute(Mail.SMTP_RELAY_ALLOWED_ATTRIBUTE.getName(), AttributeValue.of(false)))
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).isEmpty();
    }

    @Test
    public void matchShouldReturnRecipientWhenEverythingMatches() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .attribute(new Attribute(Mail.SMTP_AUTH_USER, AttributeValue.of(MailAddressFixture.ANY_AT_JAMES.asString())))
            .attribute(new Attribute(Mail.JMAP_AUTH_USER, AttributeValue.of(MailAddressFixture.ANY_AT_JAMES.asString())))
            .attribute(Mail.SENT_BY_MAILET_ATTRIBUTE)
            .attribute(Mail.SENT_BY_WEBADMIN_ATTRIBUTE)
            .attribute(Mail.SMTP_RELAY_ALLOWED_ATTRIBUTE)
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).containsExactly(MailAddressFixture.ANY_AT_JAMES);
    }

    @Test
    public void matchShouldReturnAllRecipientsOnMatch() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipients(MailAddressFixture.ANY_AT_JAMES, MailAddressFixture.ANY_AT_JAMES2)
            .attribute(Mail.SENT_BY_WEBADMIN_ATTRIBUTE)
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).containsExactlyInAnyOrder(MailAddressFixture.ANY_AT_JAMES, MailAddressFixture.ANY_AT_JAMES2);
    }

    @Test
    public void matchShouldReturnEmptyCollectionWhenNoAttributesAreSet() throws Exception {
        FakeMail fakeMail = FakeMail.builder()
            .name("mail")
            .recipient(MailAddressFixture.ANY_AT_JAMES)
            .build();

        Collection<MailAddress> results = testee.match(fakeMail);

        assertThat(results).isEmpty();
    }
}
