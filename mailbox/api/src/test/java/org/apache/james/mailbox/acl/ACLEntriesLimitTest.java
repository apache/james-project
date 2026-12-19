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
package org.apache.james.mailbox.acl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.IntStream;

import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxACL.EntryKey;
import org.apache.james.mailbox.model.MailboxACL.Rfc4314Rights;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableMap;

class ACLEntriesLimitTest {
    private static final ACLEntriesLimit LIMIT = new ACLEntriesLimit(1000);
    private static final EntryKey NEW_USER = EntryKey.createUserEntryKey("new@james.org");
    private static final EntryKey EXISTING_USER = EntryKey.createUserEntryKey("user0@james.org");
    private static final Rfc4314Rights RIGHTS = new Rfc4314Rights(MailboxACL.Right.Read, MailboxACL.Right.Lookup);

    @AfterEach
    void tearDown() {
        System.clearProperty(ACLEntriesLimit.MAX_ACL_ENTRIES_PROPERTY);
    }

    @Test
    void shouldAcceptAnEntryUpToTheLimit() throws Exception {
        assertThat(LIMIT.isExceeded(aclOf(999), MailboxACL.command().key(NEW_USER).rights(RIGHTS).asAddition())).isFalse();
        assertThat(LIMIT.isExceeded(aclOf(999), MailboxACL.command().key(NEW_USER).rights(RIGHTS).asReplacement())).isFalse();
    }

    @Test
    void shouldRefuseANewEntryAboveTheLimit() throws Exception {
        assertThat(LIMIT.isExceeded(aclOf(1000), MailboxACL.command().key(NEW_USER).rights(RIGHTS).asAddition())).isTrue();
        assertThat(LIMIT.isExceeded(aclOf(1000), MailboxACL.command().key(NEW_USER).rights(RIGHTS).asReplacement())).isTrue();
        assertThat(LIMIT.isExceeded(aclOf(1500), MailboxACL.command().key(NEW_USER).rights(RIGHTS).asReplacement())).isTrue();
    }

    @Test
    void shouldAcceptToChangeOrRemoveTheEntriesOfAnACLAboveTheLimit() throws Exception {
        MailboxACL acl = aclOf(1500);

        assertThat(LIMIT.isExceeded(acl, MailboxACL.command().key(EXISTING_USER).rights(MailboxACL.FULL_RIGHTS).asAddition())).isFalse();
        assertThat(LIMIT.isExceeded(acl, MailboxACL.command().key(EXISTING_USER).rights(MailboxACL.FULL_RIGHTS).asReplacement())).isFalse();
        assertThat(LIMIT.isExceeded(acl, MailboxACL.command().key(EXISTING_USER).rights(RIGHTS).asRemoval())).isFalse();
        assertThat(LIMIT.isExceeded(acl, MailboxACL.command().key(EXISTING_USER).noRights().asReplacement())).isFalse();
        assertThat(LIMIT.isExceeded(acl, MailboxACL.command().key(NEW_USER).rights(RIGHTS).asRemoval())).isFalse();
    }

    @Test
    void shouldNotLimitWhenMinusOne() throws Exception {
        System.setProperty(ACLEntriesLimit.MAX_ACL_ENTRIES_PROPERTY, "-1");

        assertThat(ACLEntriesLimit.fromSystemProperties()
            .isExceeded(aclOf(1500), MailboxACL.command().key(NEW_USER).rights(RIGHTS).asAddition())).isFalse();
    }

    @Test
    void shouldDefaultTo1000() {
        assertThat(ACLEntriesLimit.fromSystemProperties()).isEqualTo(new ACLEntriesLimit(1000));
    }

    @Test
    void shouldRejectOtherNegativeValues() {
        System.setProperty(ACLEntriesLimit.MAX_ACL_ENTRIES_PROPERTY, "-2");

        assertThatThrownBy(ACLEntriesLimit::fromSystemProperties)
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static MailboxACL aclOf(int size) {
        return new MailboxACL(IntStream.range(0, size)
            .boxed()
            .collect(ImmutableMap.toImmutableMap(i -> EntryKey.createUserEntryKey("user" + i + "@james.org"), i -> RIGHTS)));
    }
}
