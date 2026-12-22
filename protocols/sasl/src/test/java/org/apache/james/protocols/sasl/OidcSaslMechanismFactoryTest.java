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

package org.apache.james.protocols.sasl;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.commons.configuration2.BaseHierarchicalConfiguration;
import org.junit.jupiter.api.Test;

class OidcSaslMechanismFactoryTest {
    private final BaseHierarchicalConfiguration configuration = new BaseHierarchicalConfiguration();

    @Test
    void shouldRequireSslByDefault() {
        assertThat(new OauthBearerSaslMechanismFactory().requiresSsl(configuration)).isTrue();
        assertThat(new XOauth2SaslMechanismFactory().requiresSsl(configuration)).isTrue();
    }

    @Test
    void shouldFallBackToPlainAuthDisallowed() {
        configuration.addProperty("plainAuthDisallowed", false);

        assertThat(new OauthBearerSaslMechanismFactory().requiresSsl(configuration)).isFalse();
    }

    @Test
    void requireSslShouldPrevailOverPlainAuthDisallowed() {
        configuration.addProperty("plainAuthDisallowed", false);
        configuration.addProperty("auth.requireSSL", true);

        assertThat(new OauthBearerSaslMechanismFactory().requiresSsl(configuration)).isTrue();
    }

    @Test
    void shouldIgnorePlainAuthDisallowedWhenTheServerSetsItsDefault() {
        configuration.addProperty("plainAuthDisallowed", false);

        assertThat(new OauthBearerSaslMechanismFactory(true).requiresSsl(configuration)).isTrue();
    }

    @Test
    void shouldHonorRequireSslWhenTheServerSetsItsDefault() {
        configuration.addProperty("auth.requireSSL", false);

        assertThat(new OauthBearerSaslMechanismFactory(true).requiresSsl(configuration)).isFalse();
    }
}
