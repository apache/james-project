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

package org.apache.james.mailbox.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import nl.jqno.equalsverifier.EqualsVerifier;

class PostgresMessageIdTest {
    @Test
    void shouldRespectBeanContract() {
        EqualsVerifier.forClass(PostgresMessageId.class).verify();
    }

    @Test
    void compareToShouldBeConsistentWithEquals() {
        PostgresMessageId id = PostgresMessageId.Factory.of(UUID.fromString("1e6f0d12-3456-11ee-8000-000000000001"));
        PostgresMessageId sameId = PostgresMessageId.Factory.of(UUID.fromString("1e6f0d12-3456-11ee-8000-000000000001"));
        PostgresMessageId otherId = PostgresMessageId.Factory.of(UUID.fromString("1e6f0d12-3456-11ee-8000-000000000002"));

        assertThat(id.compareTo(sameId)).isZero();
        assertThat(id.compareTo(otherId)).isNegative();
        assertThat(otherId.compareTo(id)).isPositive();
    }
}
