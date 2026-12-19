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

import org.apache.james.core.quota.QuotaSizeLimit;
import org.apache.james.core.quota.QuotaSizeUsage;
import org.apache.james.events.DeserializationResult;
import org.apache.james.mailbox.events.MailboxEvents.QuotaUsageUpdatedEvent;
import org.apache.james.mailbox.model.Quota;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class QuotaSizeTest {
    private static final String POINTER = "/QuotaUsageUpdatedEvent/sizeQuota";

    private static String write(Quota<QuotaSizeLimit, QuotaSizeUsage> value) {
        return serializeField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, value), POINTER);
    }

    private static DeserializationResult deserialize(String json) {
        return deserializeWithField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA), POINTER, json);
    }

    private static Quota<QuotaSizeLimit, QuotaSizeUsage> read(String json) {
        return ((QuotaUsageUpdatedEvent) deserialize(json).event()).getSizeQuota();
    }

    private static String writeLimit(QuotaSizeLimit limit) {
        return serializeField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, quota(QuotaSizeUsage.size(12), limit)), POINTER + "/limit");
    }

    private static DeserializationResult deserializeLimit(String json) {
        return deserializeWithField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA), POINTER + "/limit", json);
    }

    private static QuotaSizeLimit readLimit(String json) {
        return ((QuotaUsageUpdatedEvent) deserializeLimit(json).event()).getSizeQuota().getLimit();
    }

    private static String writeUsage(QuotaSizeUsage usage) {
        return serializeField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, quota(usage, QuotaSizeLimit.size(100))), POINTER + "/used");
    }

    private static DeserializationResult deserializeUsage(String json) {
        return deserializeWithField(quotaUsageUpdated(QUOTA_ROOT, COUNT_QUOTA, SIZE_QUOTA), POINTER + "/used", json);
    }

    private static QuotaSizeUsage readUsage(String json) {
        return ((QuotaUsageUpdatedEvent) deserializeUsage(json).event()).getSizeQuota().getUsed();
    }

    private static Quota<QuotaSizeLimit, QuotaSizeUsage> quota(QuotaSizeUsage usage, QuotaSizeLimit limit) {
        return Quota.<QuotaSizeLimit, QuotaSizeUsage>builder()
            .used(usage)
            .computedLimit(limit)
            .build();
    }


    @Test
    void quotaSizeLimitShouldBeWellSerialized() {
        assertThat(writeLimit(QuotaSizeLimit.size(18)))
            .isEqualTo("18");
    }

    @Test
    void quotaSizeLimitShouldBeWellDeSerialized() {
        assertThat(readLimit("18"))
            .isEqualTo(QuotaSizeLimit.size(18));
    }

    @Test
    void quotaSizeLimitShouldBeWellSerializedWhenUnlimited() {
        assertThat(writeLimit(QuotaSizeLimit.unlimited()))
            .isEqualTo("null");
    }

    @Test
    void quotaSizeLimitShouldBeWellDeSerializedWhenUnlimited() {
        assertThat(readLimit("null"))
            .isEqualTo(QuotaSizeLimit.unlimited());
    }

    @Test
    void quotaSizeLimitShouldReturnErrorWhenString() {
        assertThat(deserializeLimit("\"18\"").isSuccess())
            .isFalse();
    }

    @Test
    void quotaSizeUsageShouldBeWellSerialized() {
        assertThat(writeUsage(QuotaSizeUsage.size(18)))
            .isEqualTo("18");
    }

    @Test
    void quotaSizeUsageShouldBeWellDeSerialized() {
        assertThat(readUsage("18"))
            .isEqualTo(QuotaSizeUsage.size(18));
    }

    @Test
    void quotaSizeUsageShouldReturnErrorWhenString() {
        assertThat(deserializeUsage("\"18\"").isSuccess())
            .isFalse();
    }

    @Nested
    class LimitedQuotaSize {
        private Quota<QuotaSizeLimit, QuotaSizeUsage> limitedQuotaSizeByScopes(Quota.Scope scope) {
            return Quota.<QuotaSizeLimit, QuotaSizeUsage>builder()
                .used(QuotaSizeUsage.size(12))
                .computedLimit(QuotaSizeLimit.size(100))
                .limitForScope(QuotaSizeLimit.size(100), scope)
                .build();
        }

        @Nested
        class LimitedQuotaGlobalScope {
            private final String json = "{\"used\":12,\"limit\":100,\"limits\":{\"Global\":100}}";
            private final Quota<QuotaSizeLimit, QuotaSizeUsage> quota = limitedQuotaSizeByScopes(Quota.Scope.Global);

            @Test
            void toJsonShouldSerializeQuotaSize() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaSize() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }

        @Nested
        class LimitedQuotaDomainScope {
            private final String json = "{\"used\":12,\"limit\":100,\"limits\":{\"Domain\":100}}";
            private final Quota<QuotaSizeLimit, QuotaSizeUsage> quota = limitedQuotaSizeByScopes(Quota.Scope.Domain);

            @Test
            void toJsonShouldSerializeQuotaSize() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaSize() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }

        @Nested
        class LimitedQuotaUserScope {
            private final String json = "{\"used\":12,\"limit\":100,\"limits\":{\"User\":100}}";
            private final Quota<QuotaSizeLimit, QuotaSizeUsage> quota = limitedQuotaSizeByScopes(Quota.Scope.User);

            @Test
            void toJsonShouldSerializeQuotaSize() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaSize() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }
    }

    @Nested
    class UnLimitedQuotaSize {
        private Quota<QuotaSizeLimit, QuotaSizeUsage> unLimitedQuotaSizeByScopes(Quota.Scope scope) {
            return Quota.<QuotaSizeLimit, QuotaSizeUsage>builder()
                .used(QuotaSizeUsage.size(12))
                .computedLimit(QuotaSizeLimit.unlimited())
                .limitForScope(QuotaSizeLimit.unlimited(), scope)
                .build();
        }

        @Nested
        class UnLimitedQuotaGlobalScope {
            private final String json = "{\"used\":12,\"limit\":null,\"limits\":{\"Global\":null}}";
            private final Quota<QuotaSizeLimit, QuotaSizeUsage> quota = unLimitedQuotaSizeByScopes(Quota.Scope.Global);

            @Test
            void toJsonShouldSerializeQuotaSize() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaSize() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }

        @Nested
        class UnLimitedQuotaDomainScope {
            private final String json = "{\"used\":12,\"limit\":null,\"limits\":{\"Domain\":null}}";
            private final Quota<QuotaSizeLimit, QuotaSizeUsage> quota = unLimitedQuotaSizeByScopes(Quota.Scope.Domain);

            @Test
            void toJsonShouldSerializeQuotaSize() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaSize() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }

        @Nested
        class UnLimitedQuotaUserScope {
            private final String json = "{\"used\":12,\"limit\":null,\"limits\":{\"User\":null}}";
            private final Quota<QuotaSizeLimit, QuotaSizeUsage> quota = unLimitedQuotaSizeByScopes(Quota.Scope.User);

            @Test
            void toJsonShouldSerializeQuotaSize() {
                assertThatJson(write(quota))
                    .isEqualTo(json);
            }

            @Test
            void fromJsonShouldDeserializeQuotaSize() {
                assertThat(read(json))
                    .isEqualTo(quota);
                assertThat(read(json).getLimitByScope())
                    .isEqualTo(quota.getLimitByScope());
            }
        }
    }
}
