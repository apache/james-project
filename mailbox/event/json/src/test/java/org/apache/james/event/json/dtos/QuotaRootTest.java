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

package org.apache.james.event.json.dtos;

import static org.apache.james.event.json.EventFieldFixture.COUNT_QUOTA;
import static org.apache.james.event.json.EventFieldFixture.QUOTA_ROOT;
import static org.apache.james.event.json.EventFieldFixture.SIZE_QUOTA;
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.EventFieldFixture.quotaUsageUpdated;
import static org.apache.james.event.json.EventFieldFixture.serializeField;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;

import org.apache.james.core.Domain;
import org.apache.james.events.DeserializationResult;
import org.apache.james.mailbox.events.MailboxEvents.QuotaUsageUpdatedEvent;
import org.apache.james.mailbox.model.QuotaRoot;
import org.junit.jupiter.api.Test;

class QuotaRootTest {
    private static String write(QuotaRoot value) {
        return serializeField(quotaUsageUpdated(value, COUNT_QUOTA, SIZE_QUOTA), "/QuotaUsageUpdatedEvent/quotaRoot");
    }

    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA), "/QuotaUsageUpdatedEvent/quotaRoot", json);
    }

    private static QuotaRoot read(String json) {
        return ((QuotaUsageUpdatedEvent) deserialize(json).event()).getQuotaRoot();
    }

    @Test
    void quotaRootWithDomainShouldBeWellSerialized() {
        assertThat(write(QuotaRoot.quotaRoot("bob@domain.tld", Optional.of(Domain.of("domain.tld")))))
            .isEqualTo("\"bob@domain.tld\"");
    }

    @Test
    void quotaRootWithDomainShouldBeWellDeSerialized() {
        assertThat(read("\"#private&bob@domain.tld\""))
            .isEqualTo(QuotaRoot.quotaRoot("#private&bob@domain.tld", Optional.of(Domain.of("domain.tld"))));
    }

    @Test
    void quotaRootShouldBeWellSerialized() {
        assertThat(write(QuotaRoot.quotaRoot("bob", Optional.empty())))
            .isEqualTo("\"bob\"");
    }

    @Test
    void quotaRootShouldBeWellDeSerialized() {
        assertThat(read("\"#private&bob\""))
            .isEqualTo(QuotaRoot.quotaRoot("#private&bob", Optional.empty()));
    }

    @Test
    void quotaRootWithAndShouldBeWellDeSerialized() {
        assertThat(read("\"#private&bob&marley\""))
            .isEqualTo(QuotaRoot.quotaRoot("#private&bob&marley", Optional.empty()));
    }

    @Test
    void emptyQuotaRootShouldBeWellSerialized() {
        assertThat(write(QuotaRoot.quotaRoot("", Optional.empty())))
            .isEqualTo("\"\"");
    }

    @Test
    void emptyQuotaRootDeserializationShouldFail() {
        assertThat(deserialize("\"\"").isSuccess())
            .isFalse();
    }

    @Test
    void emptyQuotaRootShouldReturnErrorWhenNull() {
        assertThat(deserialize("null").isSuccess())
            .isFalse();
    }

    @Test
    void emptyQuotaRootShouldReturnErrorWhenNotString() {
        assertThat(deserialize("18").isSuccess())
            .isFalse();
    }
}
