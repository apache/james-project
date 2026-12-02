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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.apache.james.backends.rabbitmq.SimpleConnectionPool;
import org.apache.james.core.healthcheck.Result;
import org.apache.james.mailetcontainer.impl.JamesMailSpooler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;

import reactor.core.publisher.Mono;

class RabbitMQMailQueueConsumerHealthCheckTest {
    private static final String SPOOL_WORK_QUEUE = "JamesMailQueue-workqueue-spool";

    private JamesMailSpooler spooler;
    private SimpleConnectionPool connectionPool;
    private Channel channel;
    private RabbitMQMailQueueConsumerHealthCheck testee;

    @BeforeEach
    void setUp() throws Exception {
        spooler = mock(JamesMailSpooler.class);
        connectionPool = mock(SimpleConnectionPool.class);
        Connection connection = mock(Connection.class);
        channel = mock(Channel.class);
        when(connectionPool.getResilientConnection()).thenReturn(Mono.just(connection));
        when(connection.createChannel()).thenReturn(channel);
        testee = new RabbitMQMailQueueConsumerHealthCheck(spooler, new SpoolerReconnectionHandler(spooler), connectionPool);
    }

    @Test
    void checkShouldBeHealthyWhenTheSpoolWorkQueueHasConsumers() throws Exception {
        when(spooler.isRunning()).thenReturn(true);
        when(channel.consumerCount(SPOOL_WORK_QUEUE)).thenReturn(1L);

        Result result = testee.check().block();

        assertThat(result.isHealthy()).isTrue();
        verify(spooler, never()).restart();
    }

    @Test
    void checkShouldRestartTheSpoolerWhenTheSpoolWorkQueueHasNoConsumer() throws Exception {
        when(spooler.isRunning()).thenReturn(true);
        when(channel.consumerCount(SPOOL_WORK_QUEUE)).thenReturn(0L);

        Result result = testee.check().block();

        assertThat(result.isDegraded()).isTrue();
        verify(spooler).restart();
    }

    @Test
    void checkShouldOnlyMonitorTheSpoolWorkQueue() throws Exception {
        when(spooler.isRunning()).thenReturn(true);
        when(channel.consumerCount(any())).thenReturn(0L);
        when(channel.consumerCount(SPOOL_WORK_QUEUE)).thenReturn(1L);

        Result result = testee.check().block();

        assertThat(result.isHealthy()).isTrue();
        verify(spooler, never()).restart();
    }

    @Test
    void checkShouldNotMonitorASpoolerThatIsNotRunning() {
        when(spooler.isRunning()).thenReturn(false);

        Result result = testee.check().block();

        assertThat(result.isHealthy()).isTrue();
        verifyNoInteractions(connectionPool);
        verify(spooler, never()).restart();
    }
}
