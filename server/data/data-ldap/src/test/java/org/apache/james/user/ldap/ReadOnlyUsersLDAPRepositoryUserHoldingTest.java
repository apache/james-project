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

package org.apache.james.user.ldap;

import static org.apache.james.user.ldap.DockerLdapSingleton.ADMIN_PASSWORD;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.plist.PropertyListConfiguration;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.core.Username;
import org.apache.james.domainlist.api.mock.SimpleDomainList;
import org.apache.james.metrics.api.NoopGaugeRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.unboundid.ldap.sdk.LDAPConnectionPool;

/**
 * populate.ldif: uid=james-user under ou=people (description "James user", mail james-user@james.org, Kerberos
 * principal alice@JAMES.TEST) and uid=bob under ou=whatever (descriptions "bob user" and "JAMES USER", mail
 * bob@extra.org). The test adds the group cn=mail-users,ou=groups, whose only member is james-user.
 */
class ReadOnlyUsersLDAPRepositoryUserHoldingTest {
    static LdapGenericContainer ldapContainer = DockerLdapSingleton.ldapContainer;
    private static final String GROUPS = "ou=groups,dc=james,dc=org";
    private static final String MAIL_USERS_GROUP = "cn=mail-users," + GROUPS;

    @BeforeAll
    static void setUpAll() throws Exception {
        ldapContainer.start();
        LDAPConnectionPool connectionPool = adminConnectionPool();
        try {
            connectionPool.add("dn: " + GROUPS, "objectClass: organizationalUnit", "ou: groups");
            connectionPool.add("dn: " + MAIL_USERS_GROUP, "objectClass: groupOfNames", "cn: mail-users",
                "member: uid=james-user,ou=people,dc=james,dc=org");
        } finally {
            connectionPool.close();
        }
    }

    @AfterAll
    static void afterAll() throws Exception {
        LDAPConnectionPool connectionPool = adminConnectionPool();
        try {
            connectionPool.delete(MAIL_USERS_GROUP);
            connectionPool.delete(GROUPS);
        } finally {
            connectionPool.close();
            ldapContainer.stop();
        }
    }

    @Test
    void shouldReturnTheUserOfTheEntryHoldingTheValue() throws Exception {
        ReadOnlyUsersLDAPRepository testee = start(configuration("ou=people,dc=james,dc=org"));

        assertThat(testee.userHolding("description", "James user")).contains(Username.of("james-user"));
    }

    @Test
    void shouldReadTheUsernameLikeALogin() throws Exception {
        ReadOnlyUsersLDAPRepository testee = start(virtualHostingConfiguration("ou=people,dc=james,dc=org"));

        assertThat(testee.userHolding("description", "James user")).contains(Username.of("james-user@james.org"));
    }

    @Test
    void shouldReturnEmptyWhenNoEntryHoldsTheValue() throws Exception {
        ReadOnlyUsersLDAPRepository testee = start(configuration("ou=people,dc=james,dc=org"));

        assertThat(testee.userHolding("description", "nobody")).isEmpty();
    }

    @Test
    void shouldMatchTheWholeValue() throws Exception {
        ReadOnlyUsersLDAPRepository testee = start(configuration("ou=people,dc=james,dc=org"));

        assertThat(testee.userHolding("description", "James")).isEmpty();
    }

    @Test
    void shouldNotInterpretFilterSyntaxInTheValue() throws Exception {
        ReadOnlyUsersLDAPRepository testee = start(configuration("ou=people,dc=james,dc=org"));

        assertThat(testee.userHolding("description", "*")).isEmpty();
        assertThat(testee.userHolding("description", "James user)(uid=*")).isEmpty();
    }

    @Test
    void shouldCompareTheValueExactlyWhateverTheMatchingRule() throws Exception {
        ReadOnlyUsersLDAPRepository testee = start(configuration("ou=people,dc=james,dc=org"));

        // description matches case-insensitively in LDAP
        assertThat(testee.userHolding("description", "james user")).isEmpty();
        assertThat(testee.userHolding("description", "JAMES USER")).isEmpty();
    }

    @Test
    void shouldCountEveryMatchingEntryEvenWithoutTheExactValue() throws Exception {
        ReadOnlyUsersLDAPRepository testee = start(configuration("dc=james,dc=org"));

        // bob's "JAMES USER" matches too: only james-user holds the exact value, yet two entries match
        assertThat(testee.userHolding("description", "James user")).isEmpty();
    }

    @Test
    void shouldReturnEmptyWhenSeveralEntriesHoldTheValue() throws Exception {
        ReadOnlyUsersLDAPRepository testee = start(configuration("dc=james,dc=org"));

        assertThat(testee.userHolding("userPassword", "secret")).isEmpty();
    }

    @Test
    void shouldSearchTheWholeUserBase() throws Exception {
        ReadOnlyUsersLDAPRepository testee = start(configuration("dc=james,dc=org"));

        assertThat(testee.userHolding("description", "bob user")).contains(Username.of("bob"));
    }

    @Test
    void shouldIgnoreEntriesOnlyUnderTheListingBase() throws Exception {
        HierarchicalConfiguration<ImmutableNode> configuration = configuration("ou=people,dc=james,dc=org");
        configuration.addProperty("[@userListBase]", "dc=james,dc=org");
        ReadOnlyUsersLDAPRepository testee = start(configuration);

        assertThat(testee.userHolding("description", "bob user")).isEmpty();
    }

    @Test
    void shouldApplyTheConfiguredFilter() throws Exception {
        HierarchicalConfiguration<ImmutableNode> configuration = configuration("ou=people,dc=james,dc=org");
        configuration.addProperty("[@filter]", "(uid=bob)");
        ReadOnlyUsersLDAPRepository testee = start(configuration);

        assertThat(testee.userHolding("description", "James user")).isEmpty();
    }

    @Test
    void shouldSearchPerDomainBaseDNs() throws Exception {
        HierarchicalConfiguration<ImmutableNode> configuration = virtualHostingConfiguration("ou=people,dc=james,dc=org");
        configuration.addProperty("domains.extra.org", "ou=whatever,dc=james,dc=org");
        ReadOnlyUsersLDAPRepository testee = start(configuration);

        assertThat(testee.userHolding("description", "bob user")).contains(Username.of("bob@extra.org"));
    }

    @Test
    void shouldCountOnceAnEntryFoundUnderOverlappingBaseDNs() throws Exception {
        HierarchicalConfiguration<ImmutableNode> configuration = virtualHostingConfiguration("dc=james,dc=org");
        // bob's entry is returned by the search of the user base and by the one of its own domain
        configuration.addProperty("domains.extra.org", "ou=whatever,dc=james,dc=org");
        ReadOnlyUsersLDAPRepository testee = start(configuration);

        assertThat(testee.userHolding("description", "bob user")).contains(Username.of("bob@extra.org"));
    }

    @Test
    void shouldRejectAnEntryOutsideTheBaseOfItsOwnDomain() throws Exception {
        HierarchicalConfiguration<ImmutableNode> configuration = virtualHostingConfiguration("ou=people,dc=james,dc=org");
        // james-user@james.org logs in under ou=whatever, yet its entry is found under the user base
        configuration.addProperty("domains.james.org", "ou=whatever,dc=james,dc=org");
        ReadOnlyUsersLDAPRepository testee = start(configuration);

        assertThat(testee.userHolding("mail", "james-user@james.org")).isEmpty();
    }

    @Test
    void shouldReturnTheUserOfAnEntryOfTheRestrictionGroup() throws Exception {
        HierarchicalConfiguration<ImmutableNode> configuration = configuration("ou=people,dc=james,dc=org");
        restrictTo(configuration, MAIL_USERS_GROUP);
        ReadOnlyUsersLDAPRepository testee = start(configuration);

        assertThat(testee.userHolding("description", "James user")).contains(Username.of("james-user"));
    }

    @Test
    void shouldRejectAnEntryHoldingTheValueOutsideTheRestrictionGroup() throws Exception {
        HierarchicalConfiguration<ImmutableNode> configuration = configuration("dc=james,dc=org");
        restrictTo(configuration, MAIL_USERS_GROUP);
        ReadOnlyUsersLDAPRepository testee = start(configuration);

        // bob's entry holds the value, and is found without the restriction (shouldSearchTheWholeUserBase), but bob
        // is not a member of the group
        assertThat(testee.userHolding("description", "bob user")).isEmpty();
    }

    private static void restrictTo(HierarchicalConfiguration<ImmutableNode> configuration, String group) {
        configuration.addProperty("restriction[@memberAttribute]", "member");
        configuration.addProperty("restriction.group", group);
    }

    private static LDAPConnectionPool adminConnectionPool() throws Exception {
        return new LDAPConnectionFactory(LdapRepositoryConfiguration.from(configuration("dc=james,dc=org"))).getLdapConnectionPool();
    }

    private static ReadOnlyUsersLDAPRepository start(HierarchicalConfiguration<ImmutableNode> configuration) throws Exception {
        ReadOnlyUsersLDAPRepository ldapRepository = new ReadOnlyUsersLDAPRepository(new SimpleDomainList(), new NoopGaugeRegistry(),
            LdapRepositoryConfiguration.from(configuration));
        ldapRepository.configure(configuration);
        ldapRepository.init();
        return ldapRepository;
    }

    private static HierarchicalConfiguration<ImmutableNode> configuration(String userBase) {
        PropertyListConfiguration configuration = new PropertyListConfiguration();
        configuration.addProperty("[@ldapHost]", ldapContainer.getLdapHost());
        configuration.addProperty("[@principal]", "cn=admin,dc=james,dc=org");
        configuration.addProperty("[@credentials]", ADMIN_PASSWORD);
        configuration.addProperty("[@userBase]", userBase);
        configuration.addProperty("[@userIdAttribute]", "uid");
        configuration.addProperty("[@userObjectClass]", "inetOrgPerson");
        configuration.addProperty("[@connectionTimeout]", "2000");
        configuration.addProperty("[@readTimeout]", "2000");
        return configuration;
    }

    private static HierarchicalConfiguration<ImmutableNode> virtualHostingConfiguration(String userBase) {
        HierarchicalConfiguration<ImmutableNode> configuration = configuration(userBase);
        configuration.setProperty("[@userIdAttribute]", "mail");
        configuration.addProperty("supportsVirtualHosting", true);
        configuration.addProperty("enableVirtualHosting", true);
        return configuration;
    }
}
