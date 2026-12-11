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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import java.util.function.Consumer;

import org.apache.james.UserEntityValidator;
import org.apache.james.core.Domain;
import org.apache.james.core.MailAddress;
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

import reactor.core.publisher.Flux;

public class AliasReverseResolverImplTest implements AliasReverseResolverContract {

    AbstractRecipientRewriteTable recipientRewriteTable;
    AliasReverseResolverImpl aliasReverseResolver;
    MemoryDomainList domainList;

    @BeforeEach
    void setup() throws Exception {
        setup(RecipientRewriteTableConfiguration.DEFAULT_ENABLED);
    }

    private void setup(RecipientRewriteTableConfiguration configuration) throws Exception {
        recipientRewriteTable = new MemoryRecipientRewriteTable();

        DNSService dnsService = mock(DNSService.class);
        domainList = new MemoryDomainList(dnsService);
        domainList.configure(DomainListConfiguration.DEFAULT);
        domainList.addDomain(DOMAIN);
        domainList.addDomain(OTHER_DOMAIN);
        recipientRewriteTable.setDomainList(domainList);
        recipientRewriteTable.setUsersRepository(MemoryUsersRepository.withVirtualHosting(domainList));
        recipientRewriteTable.setUserEntityValidator(UserEntityValidator.NOOP);
        recipientRewriteTable.setConfiguration(configuration);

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
        setup(new RecipientRewriteTableConfiguration(true, 3));
        Username aliasBis = Username.of("aliasbis@example.com");
        Username aliasTer = Username.of("aliaster@example.com");
        redirectUser(USER_ALIAS).to(USER);
        redirectUser(aliasBis).to(USER_ALIAS);
        redirectUser(aliasTer).to(aliasBis);

        assertThat(recipientRewriteTable.getResolvedMappings(aliasBis.getLocalPart(), DOMAIN)).isNotEmpty();
        assertThatThrownBy(() -> recipientRewriteTable.getResolvedMappings(aliasTer.getLocalPart(), DOMAIN))
            .isInstanceOf(RecipientRewriteTable.TooManyMappingException.class);
        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream())
            .containsExactlyInAnyOrder(USER.asMailAddress(), USER_ALIAS.asMailAddress(), aliasBis.asMailAddress());
    }

    @Test
    void listAddressesShouldNotFailOnADomainSelfAlias() throws Exception {
        recipientRewriteTable.addDomainAliasMapping(MappingSource.fromDomain(DOMAIN), DOMAIN);

        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream())
            .containsExactly(USER.asMailAddress());
    }

    @Test
    void listAddressesShouldNotFailOnADomainAliasTwoDomainCycle() throws Exception {
        recipientRewriteTable.addDomainAliasMapping(MappingSource.fromDomain(DOMAIN), OTHER_DOMAIN);
        recipientRewriteTable.addDomainAliasMapping(MappingSource.fromDomain(OTHER_DOMAIN), DOMAIN);

        assertThatCode(() -> Flux.from(aliasReverseResolver.listAddresses(USER)).collectList().block())
            .doesNotThrowAnyException();
    }

    @Test
    void listAddressesShouldStopADomainAliasChainAtTheMappingLimit() throws Exception {
        int recursionLevel = 10;
        for (int i = 0; i <= recursionLevel; i++) {
            domainList.addDomain(Domain.of("domain" + i + ".tld"));
            Domain to = i == 0 ? DOMAIN : Domain.of("domain" + (i - 1) + ".tld");
            recipientRewriteTable.addDomainAliasMapping(MappingSource.fromDomain(Domain.of("domain" + i + ".tld")), to);
        }

        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream())
            .contains(USER.withOtherDomain(Domain.of("domain8.tld")).asMailAddress())
            .doesNotContain(USER.withOtherDomain(Domain.of("domain9.tld")).asMailAddress());
    }

    @Test
    void listAddressesShouldNotContainAnAliasDomainAddressRedirectedAtAnIntermediateAliasDomain() throws Exception {
        Domain thirdDomain = Domain.of("third.tld");
        domainList.addDomain(thirdDomain);
        redirectDomain(OTHER_DOMAIN).to(DOMAIN);
        redirectDomain(thirdDomain).to(OTHER_DOMAIN);
        recipientRewriteTable.addAddressMapping(MappingSource.fromUser(USER.withOtherDomain(OTHER_DOMAIN)), OTHER_USER.asString());

        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream())
            .containsExactly(USER.asMailAddress());
    }

    @Test
    void listAddressesShouldContainAddressesOfAnAliasDomainChain() throws Exception {
        Domain thirdDomain = Domain.of("third.tld");
        domainList.addDomain(thirdDomain);
        redirectDomain(OTHER_DOMAIN).to(DOMAIN);
        redirectDomain(thirdDomain).to(OTHER_DOMAIN);

        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream())
            .containsExactlyInAnyOrder(USER.asMailAddress(),
                USER.withOtherDomain(OTHER_DOMAIN).asMailAddress(),
                USER.withOtherDomain(thirdDomain).asMailAddress());
    }

    @Test
    void hasAddressShouldBeFalseWhenDeliveryExceedsTheMappingLimitBecauseTheUserForwards() throws Exception {
        setup(new RecipientRewriteTableConfiguration(true, 2));
        redirectUser(USER_ALIAS).to(USER);
        recipientRewriteTable.addForwardMapping(MappingSource.fromUser(USER), "forwarded@" + OTHER_DOMAIN.asString());

        assertThatThrownBy(() -> recipientRewriteTable.getResolvedMappings(USER_ALIAS.getLocalPart(), DOMAIN))
            .isInstanceOf(RecipientRewriteTable.TooManyMappingException.class);
        assertThat(aliasReverseResolver.hasAddress(USER, USER_ALIAS.asMailAddress()).block()).isFalse();
    }

    @Test
    void listAddressesShouldContainAliasesWhenTheUserForwardsWithoutKeepingACopy() throws Exception {
        redirectUser(USER_ALIAS).to(USER);
        recipientRewriteTable.addForwardMapping(MappingSource.fromUser(USER), "forwarded@" + OTHER_DOMAIN.asString());

        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream())
            .containsExactlyInAnyOrder(USER.asMailAddress(), USER_ALIAS.asMailAddress());
    }

    @Test
    void listAddressesShouldContainAliasesWhenTheUserForwardsAndKeepsACopy() throws Exception {
        redirectUser(USER_ALIAS).to(USER);
        recipientRewriteTable.addForwardMapping(MappingSource.fromUser(USER), USER.asString());
        recipientRewriteTable.addForwardMapping(MappingSource.fromUser(USER), "forwarded@" + OTHER_DOMAIN.asString());

        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream())
            .containsExactlyInAnyOrder(USER.asMailAddress(), USER_ALIAS.asMailAddress());
    }

    @Test
    void listAddressesShouldNotContainAnAddressRedirectedToTheForwardTargetOfTheUser() throws Exception {
        Domain thirdDomain = Domain.of("third.tld");
        domainList.addDomain(thirdDomain);
        redirectDomain(OTHER_DOMAIN).to(DOMAIN);
        redirectDomain(thirdDomain).to(OTHER_DOMAIN);
        recipientRewriteTable.addAddressMapping(MappingSource.fromUser(USER.withOtherDomain(OTHER_DOMAIN)), OTHER_USER.asString());
        recipientRewriteTable.addForwardMapping(MappingSource.fromUser(USER), OTHER_USER.asString());

        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream())
            .containsExactly(USER.asMailAddress());
    }

    @Test
    void hasAddressShouldBeTrueWhenTheForwardTargetOfTheUserIsInError() throws Exception {
        redirectUser(USER_ALIAS).to(USER);
        recipientRewriteTable.addForwardMapping(MappingSource.fromUser(USER), USER.asString());
        recipientRewriteTable.addForwardMapping(MappingSource.fromUser(USER), OTHER_USER.asString());
        recipientRewriteTable.addErrorMapping(MappingSource.fromUser(OTHER_USER), "550 disabled");

        assertThat(aliasReverseResolver.hasAddress(USER, USER_ALIAS.asMailAddress()).block()).isTrue();
    }

    @Test
    void hasAddressShouldAgreeWithListAddresses() throws Exception {
        redirectUser(USER_ALIAS).to(USER);
        redirectDomain(OTHER_DOMAIN).to(DOMAIN);
        recipientRewriteTable.addAddressMapping(MappingSource.fromUser(USER.withOtherDomain(OTHER_DOMAIN)), OTHER_USER.asString());
        recipientRewriteTable.addGroupMapping(MappingSource.fromUser("group", DOMAIN), USER.asString());

        assertThat(aliasReverseResolver.hasAddress(USER, USER_ALIAS.asMailAddress()).block()).isTrue();
        assertThat(aliasReverseResolver.hasAddress(USER, USER_ALIAS.withOtherDomain(OTHER_DOMAIN).asMailAddress()).block()).isTrue();
        assertThat(aliasReverseResolver.hasAddress(USER, USER.withOtherDomain(OTHER_DOMAIN).asMailAddress()).block()).isFalse();
        assertThat(aliasReverseResolver.hasAddress(USER, Username.of("group@example.com").asMailAddress()).block()).isFalse();
        assertThat(aliasReverseResolver.hasAddress(USER, OTHER_USER.asMailAddress()).block()).isFalse();
    }

    @Test
    void refusingASenderShouldNotReadTheAliasesOfTheUser() throws Exception {
        for (int i = 0; i < 20; i++) {
            redirectUser(Username.of("alias" + i + "@" + DOMAIN.asString())).to(USER);
        }
        redirectDomain(OTHER_DOMAIN).to(DOMAIN);
        AbstractRecipientRewriteTable spy = spy(recipientRewriteTable);

        assertThat(new CanSendFromImpl(new AliasReverseResolverImpl(spy)).userCanSendFrom(USER, OTHER_USER)).isFalse();

        verify(spy, never()).listSources(any());
        verify(spy, atMost(4)).getStoredMappings(any());
    }

    @Test
    void listAddressesShouldBeTruncatedWhenExceedingMaxLookups() throws Exception {
        int maxLookups = 10;
        setup(new RecipientRewriteTableConfiguration(true, 10, maxLookups));
        for (int i = 0; i < 20; i++) {
            redirectUser(Username.of("alias" + i + "@" + DOMAIN.asString())).to(USER);
            Domain aliasDomain = Domain.of("domain" + i + ".tld");
            domainList.addDomain(aliasDomain);
            redirectDomain(aliasDomain).to(DOMAIN);
            // redirected addresses are not listed, yet looking them up is not free
            recipientRewriteTable.addAddressMapping(MappingSource.fromUser(USER.withOtherDomain(aliasDomain)), OTHER_USER.asString());
        }

        MailAddress alias = Username.of("alias19@example.com").asMailAddress();
        assertThat(lookupsOf(resolver -> assertThat(resolver.listAddresses(USER).collectList().block()).contains(alias)))
            .isEqualTo(maxLookups);
    }

    @Test
    void acceptingASenderShouldNotLookupTheAliasDomainsOfOtherAliases() throws Exception {
        for (int i = 0; i < 20; i++) {
            redirectUser(Username.of("alias" + i + "@" + DOMAIN.asString())).to(USER);
            Domain aliasDomain = Domain.of("domain" + i + ".tld");
            domainList.addDomain(aliasDomain);
            redirectDomain(aliasDomain).to(DOMAIN);
        }

        MailAddress sender = Username.of("alias19@domain19.tld").asMailAddress();
        assertThat(lookupsOf(resolver -> assertThat(resolver.hasAddress(USER, sender).block()).isTrue()))
            .isLessThan(60);
    }

    @Test
    void hasAddressShouldRefuseASenderWhoseResolutionExceedsMaxLookups() throws Exception {
        int maxLookups = 10;
        setup(new RecipientRewriteTableConfiguration(true, 10, maxLookups));
        for (int i = 0; i < 20; i++) {
            recipientRewriteTable.addAddressMapping(MappingSource.fromUser("sender", DOMAIN), "target" + i + "@example.com");
        }

        MailAddress sender = Username.of("sender@example.com").asMailAddress();
        assertThat(lookupsOf(resolver -> assertThat(resolver.hasAddress(USER, sender).block()).isFalse()))
            .isEqualTo(maxLookups);
    }

    @Test
    void refusingAGroupShouldNotLookupItsMembers() throws Exception {
        for (int i = 0; i < 20; i++) {
            recipientRewriteTable.addGroupMapping(MappingSource.fromUser("group", DOMAIN), "member" + i + "@example.com");
        }
        recipientRewriteTable.addGroupMapping(MappingSource.fromUser("group", DOMAIN), USER.asString());

        MailAddress sender = Username.of("group@example.com").asMailAddress();
        assertThat(lookupsOf(resolver -> assertThat(resolver.hasAddress(USER, sender).block()).isFalse()))
            .isLessThanOrEqualTo(4);
    }

    @Test
    void groupMembersShouldNotSendAsAGroupOfAnAliasDomain() throws Exception {
        MailAddress group = USER.withOtherDomain(OTHER_DOMAIN).asMailAddress();
        redirectDomain(OTHER_DOMAIN).to(DOMAIN);
        addGroupMapping(group.asString(), USER);
        addGroupMapping(group.asString(), OTHER_USER);

        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream()).doesNotContain(group);
        assertThat(aliasReverseResolver.hasAddress(USER, group).block()).isFalse();
    }

    @Test
    void hasAddressShouldRefuseAnAliasThatCanNotBeFoundWithinMaxLookups() throws Exception {
        setup(new RecipientRewriteTableConfiguration(true, 10, 3));
        redirectUser(USER_ALIAS).to(USER);

        assertThat(aliasReverseResolver.hasAddress(USER, USER_ALIAS.asMailAddress()).block()).isFalse();
    }

    @Test
    void errorMappingsShouldNotPreventSendingFromAnAliasDomain() throws Exception {
        MailAddress sender = USER.withOtherDomain(OTHER_DOMAIN).asMailAddress();
        redirectDomain(OTHER_DOMAIN).to(DOMAIN);
        recipientRewriteTable.addErrorMapping(MappingSource.fromDomain(OTHER_DOMAIN), "550 disabled");

        assertThat(Flux.from(aliasReverseResolver.listAddresses(USER)).toStream()).contains(sender);
        assertThat(aliasReverseResolver.hasAddress(USER, sender).block()).isTrue();
    }

    private long lookupsOf(Consumer<AliasReverseResolverImpl> operation) {
        AbstractRecipientRewriteTable spy = spy(recipientRewriteTable);
        operation.accept(new AliasReverseResolverImpl(spy));
        return mockingDetails(spy).getInvocations().stream()
            .map(invocation -> invocation.getMethod().getName())
            .filter(method -> method.equals("listSources") || method.equals("getStoredMappings"))
            .count();
    }
}
