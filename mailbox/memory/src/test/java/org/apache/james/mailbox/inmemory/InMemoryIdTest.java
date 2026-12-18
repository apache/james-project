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

package org.apache.james.mailbox.inmemory;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import nl.jqno.equalsverifier.EqualsVerifier;

class InMemoryIdTest {
    @Test
    void shouldRespectBeanContract() {
        EqualsVerifier.forClass(InMemoryId.class)
            .usingGetClass()
            .verify();
    }

    @Test
    void compareToShouldBeConsistentWithEquals() {
        InMemoryId id = InMemoryId.of(1L);
        InMemoryId sameId = InMemoryId.of(1L);
        InMemoryId otherId = InMemoryId.of(1L << 32);

        assertThat(id.compareTo(sameId)).isZero();
        assertThat(id.compareTo(otherId)).isNegative();
        assertThat(otherId.compareTo(id)).isPositive();
    }
}
