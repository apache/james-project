/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 * http://www.apache.org/licenses/LICENSE-2.0                   *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ***************************************************************/

package org.apache.james.rrt.lib;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import org.apache.james.UserEntityValidator;
import org.apache.james.core.Domain;
import org.apache.james.core.Username;
import org.apache.james.dnsservice.api.DNSService;
import org.apache.james.domainlist.lib.DomainListConfiguration;
import org.apache.james.domainlist.memory.MemoryDomainList;
import org.apache.james.rrt.api.AliasReverseResolver;
import org.apache.james.rrt.api.RecipientRewriteTable;
import org.apache.james.rrt.api.RecipientRewriteTableConfiguration;
import org.apache.james.rrt.memory.MemoryRecipientRewriteTable;
import org.apache.james.user.memory.MemoryUsersRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class AliasReverseResolverImplTest implements AliasReverseResolverContract {

    AbstractRecipientRewriteTable recipientRewriteTable;
    AliasReverseResolverImpl aliasReverseResolver;

    @BeforeEach
    void setup() throws Exception {
        recipientRewriteTable = new MemoryRecipientRewriteTable();

        DNSService dnsService = mock(DNSService.class);
        MemoryDomainList domainList = new MemoryDomainList(dnsService);
        domainList.configure(DomainListConfiguration.DEFAULT);
        domainList.addDomain(DOMAIN);
        domainList.addDomain(OTHER_DOMAIN);
        recipientRewriteTable.setDomainList(domainList);
        recipientRewriteTable.setUsersRepository(MemoryUsersRepository.withVirtualHosting(domainList));
        recipientRewriteTable.setUserEntityValidator(UserEntityValidator.NOOP);
        recipientRewriteTable.setConfiguration(RecipientRewriteTableConfiguration.DEFAULT_ENABLED);

        this.aliasReverseResolver = new AliasReverseResolverImpl(recipientRewriteTable);
    }

    @Override
    public AliasReverseResolver aliasReverseResolver() {
        return aliasReverseResolver;
    }

    @Override
    public void addAliasMapping(Username alias, Username user) throws Exception {
        recipientRewriteTable.addAliasMapping(MappingSource.fromUser(alias.getLocalPart(), alias.getDomainPart().get()), user.asString());
    }

    @Override
    public void addDomainAlias(Domain alias, Domain domain) throws Exception {
        recipientRewriteTable.addDomainAliasMapping(MappingSource.fromDomain(alias), domain);
    }

    @Override
    public void addGroupMapping(String group, Username user) throws Exception {
        recipientRewriteTable.addGroupMapping(MappingSource.fromUser(Username.of(group)), user.asString());
    }

    @Test
    void listAddressesShouldAgreeWithDeliveryOnTheMappingLimit() throws Exception {
        int recursionLevel = 10;
        redirectUser(USER_ALIAS).to(USER);
        for (int i = 0; i < recursionLevel - 1; i++) {
            Username to = i == 0 ? USER_ALIAS : Username.of("alias" + (i - 1) + "@" + DOMAIN.asString());
            redirectUser(Username.of("alias" + i + "@" + DOMAIN.asString())).to(to);
        }
        redirectDomain(OTHER_DOMAIN).to(DOMAIN);

        assertThat(recipientRewriteTable.getResolvedMappings("alias7", DOMAIN)).isNotEmpty();
        assertThat(recipientRewriteTable.getResolvedMappings("alias6", OTHER_DOMAIN)).isNotEmpty();
        assertThatThrownBy(() -> recipientRewriteTable.getResolvedMappings("alias8", DOMAIN))
            .isInstanceOf(RecipientRewriteTable.TooManyMappingException.class);
        assertThatThrownBy(() -> recipientRewriteTable.getResolvedMappings("alias7", OTHER_DOMAIN))
            .isInstanceOf(RecipientRewriteTable.TooManyMappingException.class);
    }
}
