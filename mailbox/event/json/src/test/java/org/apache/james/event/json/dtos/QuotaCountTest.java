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

import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static org.apache.james.event.json.EventFieldFixture.COUNT_QUOTA;
import static org.apache.james.event.json.EventFieldFixture.QUOTA_ROOT;
import static org.apache.james.event.json.EventFieldFixture.SIZE_QUOTA;
import static org.apache.james.event.json.EventFieldFixture.deserializeWithField;
import static org.apache.james.event.json.EventFieldFixture.quotaUsageUpdated;
import static org.apache.james.event.json.EventFieldFixture.serializeField;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.core.quota.QuotaCountLimit;
import org.apache.james.core.quota.QuotaCountUsage;
import org.apache.james.events.DeserializationResult;
import org.apache.james.mailbox.events.MailboxEvents.QuotaUsageUpdatedEvent;
import org.apache.james.mailbox.model.Quota;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class QuotaCountTest {
    private static final String POINTER = "/QuotaUsageUpdatedEvent/countQuota";

    private static String write(Quota<QuotaCountLimit, QuotaCountUsage> value) {
        return serializeField(quotaUsageUpdated(QUOTA_ROOT, value, SIZE_QUOTA), POINTER);
    }

    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA), POINTER, json);
    }

    private static Quota<QuotaCountLimit, QuotaCountUsage> read(String json) {
        return ((QuotaUsageUpdatedEvent) deserialize(json).event()).getCountQuota();
    }

    private static String writeLimit(QuotaCountLimit limit) {
        return serializeField(quotaUsageUpdated(QUOTA_ROOT, quota(QuotaCountUsage.count(12), limit), SIZE_QUOTA), POINTER + "/limit");
    }

    private static DeserializationResult deserializeLimit(String json) {
        return deserializeWithField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA), POINTER + "/limit", json);
    }

    private static QuotaCountLimit readLimit(String json) {
        return ((QuotaUsageUpdatedEvent) deserializeLimit(json).event()).getCountQuota().getLimit();
    }

    private static String writeUsage(QuotaCountUsage usage) {
        return serializeField(quotaUsageUpdated(QUOTA_ROOT, quota(usage, QuotaCountLimit.count(100)), SIZE_QUOTA), POINTER + "/used");
    }

    private static DeserializationResult deserializeUsage(String json) {
        return deserializeWithField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA), POINTER + "/used", json);
    }

    private static QuotaCountUsage readUsage(String json) {
        return ((QuotaUsageUpdatedEvent) deserializeUsage(json).event()).getCountQuota().getUsed();
    }

    private static Quota<QuotaCountLimit, QuotaCountUsage> quota(QuotaCountUsage usage, QuotaCountLimit limit) {
        return Quota.<QuotaCountLimit, QuotaCountUsage>builder()
            .used(usage)
            .computedLimit(limit)
            .build();
    }

    @Test
    void quotaCountLimitShouldBeWellSerialized() {
        assertThat(writeLimit(QuotaCountLimit.count(18)))
            .isEqualTo("18");
    }

    @Test
    void quotaCountLimitShouldBeWellDeSerialized() {
        assertThat(readLimit("18"))
            .isEqualTo(QuotaCountLimit.count(18));
    }

    @Test
    void quotaCountLimitShouldBeWellSerializedWhenUnlimited() {
        assertThat(writeLimit(QuotaCountLimit.unlimited()))
            .isEqualTo("null");
    }

    @Test
    void quotaCountLimitShouldBeWellDeSerializedWhenUnlimited() {
        assertThat(readLimit("null"))
            .isEqualTo(QuotaCountLimit.unlimited());
    }

    @Test
    void quotaCountLimitShouldReturnErrorWhenString() {
        assertThat(deserializeLimit("\"18\"").isSuccess())
            .isFalse();
    }

    @Test
    void quotaCountUsageShouldBeWellSerialized() {
        assertThat(writeUsage(QuotaCountUsage.count(18)))
            .isEqualTo("18");
    }

    @Test
    void quotaCountUsageShouldBeWellDeSerialized() {
        assertThat(readUsage("18"))
            .isEqualTo(QuotaCountUsage.count(18));
    }

    @Test
    void quotaCountUsageShouldReturnErrorWhenString() {
        assertThat(deserializeUsage("\"18\"").isSuccess())
            .isFalse();
    }

    @Nested
    class LimitedQuotaCount {
        private Quota<QuotaCountLimit, QuotaCountUsage> limitedQuotaCountByScopes(Quota.Scope scope) {
            return Quota.<QuotaCountLimit, QuotaCountUsage>builder()
                .used(QuotaCountUsage.count(12))
                .computedLimit(QuotaCountLimit.count(100))
                .limitForScope(QuotaCountLimit.count(100), scope)
                .build();
        }

        @Nested
        class LimitedQuotaGlobalScope {
            private final String json = "{\"used\":12,\"limit\":100,\"limits\":{\"Global\":100}}";
            private final Quota<QuotaCountLimit, QuotaCountUsage> quota = limitedQuotaCountByScopes(Quota.Scope.Global);

            @Test
            void toJsonShouldSerializeQuotaCount() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaCount() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }

        @Nested
        class LimitedQuotaDomainScope {
            private final String json = "{\"used\":12,\"limit\":100,\"limits\":{\"Domain\":100}}";
            private final Quota<QuotaCountLimit, QuotaCountUsage> quota = limitedQuotaCountByScopes(Quota.Scope.Domain);

            @Test
            void toJsonShouldSerializeQuotaCount() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaCount() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }

        @Nested
        class LimitedQuotaUserScope {
            private final String json = "{\"used\":12,\"limit\":100,\"limits\":{\"User\":100}}";
            private final Quota<QuotaCountLimit, QuotaCountUsage> quota = limitedQuotaCountByScopes(Quota.Scope.User);

            @Test
            void toJsonShouldSerializeQuotaCount() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaCount() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }
    }

    @Nested
    class UnLimitedQuotaCount {
        private Quota<QuotaCountLimit, QuotaCountUsage> unLimitedQuotaCountByScopes(Quota.Scope scope) {
            return Quota.<QuotaCountLimit, QuotaCountUsage>builder()
                .used(QuotaCountUsage.count(12))
                .computedLimit(QuotaCountLimit.unlimited())
                .limitForScope(QuotaCountLimit.unlimited(), scope)
                .build();
        }

        @Nested
        class UnLimitedQuotaGlobalScope {
            private final String json = "{\"used\":12,\"limit\":null,\"limits\":{\"Global\":null}}";
            private final Quota<QuotaCountLimit, QuotaCountUsage> quota = unLimitedQuotaCountByScopes(Quota.Scope.Global);

            @Test
            void toJsonShouldSerializeQuotaCount() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaCount() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }

        @Nested
        class UnLimitedQuotaDomainScope {
            private final String json = "{\"used\":12,\"limit\":null,\"limits\":{\"Domain\":null}}";
            private final Quota<QuotaCountLimit, QuotaCountUsage> quota = unLimitedQuotaCountByScopes(Quota.Scope.Domain);

            @Test
            void toJsonShouldSerializeQuotaCount() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaCount() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }

        @Nested
        class UnLimitedQuotaUserScope {
            private final String json = "{\"used\":12,\"limit\":null,\"limits\":{\"User\":null}}";
            private final Quota<QuotaCountLimit, QuotaCountUsage> quota = unLimitedQuotaCountByScopes(Quota.Scope.User);

            @Test
            void toJsonShouldSerializeQuotaCount() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaCount() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }
    }

    @Nested
    class UnknownQuotaScope {
        private final String json = "{\"used\":12,\"limit\":100,\"limits\":{\"Invalid\":100}}";

        @Test
        void fromJsonShouldFailOnInvalidScope() {
            assertThat(deserialize(json).isSuccess())
                .isFalse();
        }

        @Test
        void fromJsonShouldFailOnNumericScope() {
            assertThat(deserialize("{\"used\":12,\"limit\":100,\"limits\":{\"3\":100}}").isSuccess())
                .isFalse();
        }
    }
}
