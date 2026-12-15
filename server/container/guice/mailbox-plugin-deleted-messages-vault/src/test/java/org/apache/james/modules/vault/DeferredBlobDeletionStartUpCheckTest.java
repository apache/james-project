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

package org.apache.james.modules.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.apache.james.events.EventListener;
import org.apache.james.lifecycle.api.StartUpCheck.ResultType;
import org.apache.james.mailbox.store.MailboxBlobDeletionMode;
import org.apache.james.vault.DeletedMessageVaultDeletionListener;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableSet;

class DeferredBlobDeletionStartUpCheckTest {
    @Test
    void asynchronousModeWithoutVaultListenerShouldBeBad() {
        DeferredBlobDeletionStartUpCheck check = new DeferredBlobDeletionStartUpCheck(MailboxBlobDeletionMode.ASYNCHRONOUS,
            ImmutableSet.of(mock(EventListener.ReactiveGroupEventListener.class)));

        assertThat(check.check().getResultType()).isEqualTo(ResultType.BAD);
    }

    @Test
    void asynchronousModeWithVaultListenerShouldBeGood() {
        DeferredBlobDeletionStartUpCheck check = new DeferredBlobDeletionStartUpCheck(MailboxBlobDeletionMode.ASYNCHRONOUS,
            ImmutableSet.of(mock(DeletedMessageVaultDeletionListener.class)));

        assertThat(check.check().getResultType()).isEqualTo(ResultType.GOOD);
    }

    @Test
    void synchronousModeWithoutVaultListenerShouldBeGood() {
        DeferredBlobDeletionStartUpCheck check = new DeferredBlobDeletionStartUpCheck(MailboxBlobDeletionMode.SYNCHRONOUS,
            ImmutableSet.of());

        assertThat(check.check().getResultType()).isEqualTo(ResultType.GOOD);
    }
}
