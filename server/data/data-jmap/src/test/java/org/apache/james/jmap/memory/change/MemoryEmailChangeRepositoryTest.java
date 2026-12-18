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
import java.util.concurrent.ThreadLocalRandom;

import org.apache.james.jmap.api.change.EmailChange;
import org.apache.james.jmap.api.change.EmailChangeRepository;
import org.apache.james.jmap.api.change.EmailChangeRepositoryContract;
import org.apache.james.jmap.api.change.State;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.TestMessageId;
import org.apache.james.util.concurrency.ConcurrentTestRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class MemoryEmailChangeRepositoryTest implements EmailChangeRepositoryContract {

    EmailChangeRepository emailChangeRepository;

    @BeforeEach
    void setup() {
        emailChangeRepository = new MemoryEmailChangeRepository(DEFAULT_NUMBER_OF_CHANGES);
    }

    @Override
    public EmailChangeRepository emailChangeRepository() {
        return emailChangeRepository;
    }

    @Override
    public State generateNewState() {
        return State.Factory.DEFAULT.generate();
    }

    @Override
    public MessageId generateNewMessageId() {
        return TestMessageId.of(ThreadLocalRandom.current().nextLong());
    }

    @Test
    void getSinceStateShouldSupportChangesSavedWhileReading() {
        EmailChange oldChange = spy(EmailChange.builder()
            .accountId(accountId())
            .state(generateNewState())
            .date(DATE.minusHours(2))
            .isShared(false)
            .created(generateNewMessageId())
            .build());
        EmailChange referenceChange = EmailChange.builder()
            .accountId(accountId())
            .state(generateNewState())
            .date(DATE.minusHours(1))
            .isShared(false)
            .created(generateNewMessageId())
            .build();
        EmailChange concurrentChange = EmailChange.builder()
            .accountId(accountId())
            .state(generateNewState())
            .date(DATE)
            .isShared(false)
            .created(generateNewMessageId())
            .build();
        State oldState = oldChange.getState();
        emailChangeRepository.save(oldChange).block();
        emailChangeRepository.save(referenceChange).block();

        // Saves a change in the middle of the iteration looking up the reference state
        doAnswer(invocation -> {
            emailChangeRepository.save(concurrentChange).block();
            return oldState;
        }).when(oldChange).getState();

        assertThat(emailChangeRepository.getSinceState(accountId(), referenceChange.getState(), Optional.empty()).block().getCreated())
            .containsExactlyElementsOf(concurrentChange.getCreated());
    }

    @Test
    void readsShouldSupportConcurrentSaves() throws Exception {
        EmailChange referenceChange = newChange();
        emailChangeRepository.save(referenceChange).block();

        ConcurrentTestRunner.builder()
            .operation((threadNumber, step) -> {
                emailChangeRepository.save(newChange()).block();
                emailChangeRepository.getSinceState(accountId(), State.INITIAL, Optional.empty()).block();
                emailChangeRepository.getSinceState(accountId(), referenceChange.getState(), Optional.empty()).block();
                emailChangeRepository.getLatestState(accountId()).block();
                emailChangeRepository.getLatestStateWithDelegation(accountId()).block();
            })
            .threadCount(8)
            .operationCount(100)
            .runSuccessfullyWithin(Duration.ofMinutes(1));
    }

    private EmailChange newChange() {
        return EmailChange.builder()
            .accountId(accountId())
            .state(generateNewState())
            .date(DATE)
            .isShared(false)
            .created(generateNewMessageId())
            .build();
    }
}
