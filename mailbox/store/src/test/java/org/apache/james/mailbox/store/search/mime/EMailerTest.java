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

package org.apache.james.mailbox.store.search.mime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

import nl.jqno.equalsverifier.EqualsVerifier;

class EMailerTest {
    @Test
    void eMailerShouldRespectBeanContract() {
        EqualsVerifier.forClass(EMailer.class)
            .verify();
    }

    @Test
    void compareToShouldBeConsistentWithEquals() {
        ImmutableList<EMailer> eMailers = ImmutableList.of(
            new EMailer(Optional.empty(), null, null),
            new EMailer(Optional.empty(), "bob@james.org", null),
            new EMailer(Optional.empty(), "bob@james.org", "james.org"),
            new EMailer(Optional.of("Bob"), "bob@james.org", "james.org"),
            new EMailer(Optional.of("bob"), "bob@james.org", "james.org"),
            new EMailer(Optional.of("Bob"), "BOB@james.org", "james.org"));

        assertThat(eMailers).allSatisfy(a -> assertThat(eMailers).allSatisfy(b -> {
            assertThat(a.compareTo(b) == 0).isEqualTo(a.equals(b));
            assertThat(Integer.signum(a.compareTo(b))).isEqualTo(-Integer.signum(b.compareTo(a)));
        }));
    }

    @Test
    void shouldSupportNullDomain() {
        assertThatCode(() -> new EMailer(Optional.empty(), "localPart", null))
            .doesNotThrowAnyException();
    }
}
