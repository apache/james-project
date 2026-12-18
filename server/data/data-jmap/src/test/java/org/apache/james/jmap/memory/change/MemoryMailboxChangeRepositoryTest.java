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

package org.apache.james.jmap.memory.change;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.james.jmap.api.change.MailboxChange;
import org.apache.james.jmap.api.change.MailboxChangeRepository;
import org.apache.james.jmap.api.change.MailboxChangeRepositoryContract;
import org.apache.james.jmap.api.change.State;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.TestId;
import org.apache.james.util.concurrency.ConcurrentTestRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

public class MemoryMailboxChangeRepositoryTest implements MailboxChangeRepositoryContract {
    MailboxChangeRepository mailboxChangeRepository;
    State.Factory stateFactory;
    AtomicInteger idCounter = new AtomicInteger(1000);

    @BeforeEach
    void setup() {
        mailboxChangeRepository = new MemoryMailboxChangeRepository(DEFAULT_NUMBER_OF_CHANGES);
        stateFactory = new State.DefaultFactory();
    }

    @Override
    public MailboxChangeRepository mailboxChangeRepository() {
        return mailboxChangeRepository;
    }

    @Override
    public State.Factory stateFactory() {
        return stateFactory;
    }

    @Override
    public MailboxId generateNewMailboxId() {
        return TestId.of(idCounter.incrementAndGet());
    }

    @Test
    void getSinceStateShouldSupportChangesSavedWhileReading() {
        MailboxChange oldChange = spy(MailboxChange.builder()
            .accountId(accountId())
            .state(stateFactory.generate())
            .date(DATE.minusHours(2))
            .isCountChange(false)
            .created(ImmutableList.of(generateNewMailboxId()))
            .build());
        MailboxChange referenceChange = MailboxChange.builder()
            .accountId(accountId())
            .state(stateFactory.generate())
            .date(DATE.minusHours(1))
            .isCountChange(false)
            .created(ImmutableList.of(generateNewMailboxId()))
            .build();
        MailboxChange concurrentChange = MailboxChange.builder()
            .accountId(accountId())
            .state(stateFactory.generate())
            .date(DATE)
            .isCountChange(false)
            .created(ImmutableList.of(generateNewMailboxId()))
            .build();
        State oldState = oldChange.getState();
        mailboxChangeRepository.save(oldChange).block();
        mailboxChangeRepository.save(referenceChange).block();

        // Saves a change in the middle of the iteration looking up the reference state
        doAnswer(invocation -> {
            mailboxChangeRepository.save(concurrentChange).block();
            return oldState;
        }).when(oldChange).getState();

        assertThat(mailboxChangeRepository.getSinceState(accountId(), referenceChange.getState(), Optional.empty()).block().getCreated())
            .containsExactlyElementsOf(concurrentChange.getCreated());
    }

    @Test
    void readsShouldSupportConcurrentSaves() throws Exception {
        MailboxChange referenceChange = newChange();
        mailboxChangeRepository.save(referenceChange).block();

        ConcurrentTestRunner.builder()
            .operation((threadNumber, step) -> {
                mailboxChangeRepository.save(newChange()).block();
                mailboxChangeRepository.getSinceState(accountId(), State.INITIAL, Optional.empty()).block();
                mailboxChangeRepository.getSinceState(accountId(), referenceChange.getState(), Optional.empty()).block();
                mailboxChangeRepository.getLatestState(accountId()).block();
                mailboxChangeRepository.getLatestStateWithDelegation(accountId()).block();
            })
            .threadCount(8)
            .operationCount(100)
            .runSuccessfullyWithin(Duration.ofMinutes(1));
    }

    private MailboxChange newChange() {
        return MailboxChange.builder()
            .accountId(accountId())
            .state(stateFactory.generate())
            .date(DATE)
            .isCountChange(false)
            .created(ImmutableList.of(generateNewMailboxId()))
            .build();
    }
}
