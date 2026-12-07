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

package org.apache.james.transport.matchers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.apache.james.core.MailAddress;
import org.apache.james.user.ldap.LdapRepositoryConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.unboundid.ldap.sdk.Attribute;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResultEntry;

class LDAPGroupMembersTest {
    private static final String GROUP_DN = "cn=big,ou=groups,dc=james,dc=org";

    private LDAPConnectionPool ldapConnectionPool;
    private LDAPGroupMembers testee;

    @BeforeEach
    void setUp() {
        ldapConnectionPool = mock(LDAPConnectionPool.class);
        LdapRepositoryConfiguration configuration = mock(LdapRepositoryConfiguration.class);
        when(configuration.getUserIdAttribute()).thenReturn("mail");
        when(configuration.getReturnedAttributes()).thenReturn(new String[] {"mail"});
        testee = new LDAPGroupMembers(ldapConnectionPool, configuration, GROUP_DN);
    }

    @Test
    void memberDNsShouldReadEveryRange() throws Exception {
        when(ldapConnectionPool.getEntry(GROUP_DN, "member"))
            .thenReturn(group(new Attribute("member;range=0-1", "uid=a", "uid=b")));
        when(ldapConnectionPool.getEntry(GROUP_DN, "member;range=2-*"))
            .thenReturn(group(new Attribute("member;range=2-3", "uid=c", "uid=d")));
        when(ldapConnectionPool.getEntry(GROUP_DN, "member;range=4-*"))
            .thenReturn(group(new Attribute("member;range=4-*", "uid=e")));

        assertThat(testee.memberDNs()).containsExactly("uid=a", "uid=b", "uid=c", "uid=d", "uid=e");
    }

    @Test
    void memberDNsShouldStopWhenTheServerRepeatsARange() throws Exception {
        when(ldapConnectionPool.getEntry(GROUP_DN, "member"))
            .thenReturn(group(new Attribute("member;range=0-1", "uid=a", "uid=b")));
        when(ldapConnectionPool.getEntry(GROUP_DN, "member;range=2-*"))
            .thenReturn(group(new Attribute("member;range=0-1", "uid=a", "uid=b")));

        assertThat(testee.memberDNs()).containsExactly("uid=a", "uid=b");
    }

    @Test
    void memberDNsShouldStopOnANonAdvancingRange() throws Exception {
        when(ldapConnectionPool.getEntry(GROUP_DN, "member"))
            .thenReturn(group(new Attribute("member;range=0-1", "uid=a", "uid=b")));
        when(ldapConnectionPool.getEntry(GROUP_DN, "member;range=2-*"))
            .thenReturn(group(new Attribute("member;range=2-1", "uid=c")));

        assertThat(testee.memberDNs()).containsExactly("uid=a", "uid=b");
        verify(ldapConnectionPool, times(2)).getEntry(eq(GROUP_DN), any(String[].class));
    }

    @Test
    void memberDNsShouldStopOnAGapAndKeepTheMembersReadSoFar() throws Exception {
        when(ldapConnectionPool.getEntry(GROUP_DN, "member"))
            .thenReturn(group(new Attribute("member;range=0-1", "uid=a", "uid=b")));
        when(ldapConnectionPool.getEntry(GROUP_DN, "member;range=2-*"))
            .thenReturn(group(new Attribute("member;range=5-*", "uid=f")));

        assertThat(testee.memberDNs()).containsExactly("uid=a", "uid=b");
    }

    @Test
    void memberDNsShouldStopOnAnOverflowingRange() throws Exception {
        when(ldapConnectionPool.getEntry(GROUP_DN, "member"))
            .thenReturn(group(new Attribute("member;range=0-99999999999", "uid=a")));

        assertThat(testee.memberDNs()).isEmpty();
    }

    @Test
    void memberDNsShouldReadAPlainMemberAttribute() throws Exception {
        when(ldapConnectionPool.getEntry(GROUP_DN, "member"))
            .thenReturn(group(new Attribute("Member", "uid=a", "uid=b")));

        assertThat(testee.memberDNs()).containsExactly("uid=a", "uid=b");
    }

    @Test
    void getShouldResolveMembersOfEveryRange() throws Exception {
        when(ldapConnectionPool.getEntry(GROUP_DN, "member"))
            .thenReturn(group(new Attribute("member;range=0-0", "uid=a")));
        when(ldapConnectionPool.getEntry(GROUP_DN, "member;range=1-*"))
            .thenReturn(group(new Attribute("member;range=1-*", "uid=b")));
        when(ldapConnectionPool.getEntry(eq("uid=a"), any(String[].class)))
            .thenReturn(new SearchResultEntry("uid=a", new Attribute[] {new Attribute("mail", "a@james.org")}));
        when(ldapConnectionPool.getEntry(eq("uid=b"), any(String[].class)))
            .thenReturn(new SearchResultEntry("uid=b", new Attribute[] {new Attribute("mail", "b@james.org")}));

        assertThat(testee.get()).containsOnly(new MailAddress("a@james.org"), new MailAddress("b@james.org"));
    }

    @Test
    void getShouldSkipAMemberWhoseEntryIsNotAccessible() throws Exception {
        when(ldapConnectionPool.getEntry(GROUP_DN, "member"))
            .thenReturn(group(new Attribute("member", "uid=a", "uid=b")));
        when(ldapConnectionPool.getEntry(eq("uid=a"), any(String[].class)))
            .thenThrow(new LDAPException(ResultCode.INSUFFICIENT_ACCESS_RIGHTS));
        when(ldapConnectionPool.getEntry(eq("uid=b"), any(String[].class)))
            .thenReturn(new SearchResultEntry("uid=b", new Attribute[] {new Attribute("mail", "b@james.org")}));

        assertThat(testee.get()).containsOnly(new MailAddress("b@james.org"));
    }

    @Test
    void getShouldFailWithoutCachingTheMembersWhenTheServerIsDownWhileReadingThem() throws Exception {
        when(ldapConnectionPool.getEntry(GROUP_DN, "member"))
            .thenReturn(group(new Attribute("member", "uid=a", "uid=b")));
        when(ldapConnectionPool.getEntry(eq("uid=a"), any(String[].class)))
            .thenThrow(new LDAPException(ResultCode.SERVER_DOWN))
            .thenReturn(new SearchResultEntry("uid=a", new Attribute[] {new Attribute("mail", "a@james.org")}));
        when(ldapConnectionPool.getEntry(eq("uid=b"), any(String[].class)))
            .thenReturn(new SearchResultEntry("uid=b", new Attribute[] {new Attribute("mail", "b@james.org")}));

        assertThatThrownBy(() -> testee.get());

        assertThat(testee.get()).containsOnly(new MailAddress("a@james.org"), new MailAddress("b@james.org"));
    }

    private SearchResultEntry group(Attribute members) {
        return new SearchResultEntry(GROUP_DN, new Attribute[] {members});
    }
}
