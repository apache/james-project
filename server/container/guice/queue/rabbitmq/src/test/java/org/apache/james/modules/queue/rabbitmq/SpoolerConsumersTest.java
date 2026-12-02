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

package org.apache.james.modules.queue.rabbitmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.apache.james.backends.rabbitmq.SimpleConnectionPool;
import org.apache.james.mailetcontainer.impl.JamesMailSpooler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.rabbitmq.client.Connection;

import reactor.core.publisher.Mono;

class SpoolerConsumersTest {
    private JamesMailSpooler spooler;
    private SpoolerConsumers testee;

    @BeforeEach
    void setUp() {
        spooler = mock(JamesMailSpooler.class);
        testee = new SpoolerConsumers(spooler, mock(SimpleConnectionPool.class));
    }

    @Test
    void queuesShouldOnlyContainTheSpoolWorkQueue() {
        when(spooler.getThreadCount()).thenReturn(4);

        assertThat(testee.queues()).containsExactly("JamesMailQueue-workqueue-spool");
    }

    @Test
    void queuesShouldBeEmptyWhenTheSpoolerIsDeactivated() {
        when(spooler.getThreadCount()).thenReturn(0);

        assertThat(testee.queues()).isEmpty();
    }

    @Test
    void restartShouldRestartTheSpooler() {
        Mono.from(testee.restart(mock(Connection.class))).block();

        verify(spooler).restart();
    }
}
