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

import java.util.List;

import jakarta.inject.Inject;

import org.apache.james.backends.rabbitmq.MonitoredRabbitMQConsumers;
import org.apache.james.backends.rabbitmq.SimpleConnectionPool;
import org.apache.james.mailetcontainer.impl.JamesMailSpooler;
import org.apache.james.queue.api.MailQueueFactory;
import org.apache.james.queue.rabbitmq.MailQueueName;
import org.reactivestreams.Publisher;

import com.google.common.collect.ImmutableList;
import com.rabbitmq.client.Connection;

/**
 * The consumers of the spool mail queue, restarted with the spooler.
 *
 * Other mail queues are not monitored: their consumers, if any, are not owned by the spooler (eg RemoteDelivery
 * outgoing queues) and restarting the spooler would not bring them back.
 */
public class SpoolerConsumers implements MonitoredRabbitMQConsumers {
    private static final String SPOOL_WORK_QUEUE = MailQueueName.workQueueName(MailQueueFactory.SPOOL);

    private final JamesMailSpooler spooler;
    private final SpoolerReconnectionHandler spoolerReconnectionHandler;
    private final SimpleConnectionPool connectionPool;

    @Inject
    public SpoolerConsumers(JamesMailSpooler spooler, SpoolerReconnectionHandler spoolerReconnectionHandler,
                            SimpleConnectionPool connectionPool) {
        this.spooler = spooler;
        this.spoolerReconnectionHandler = spoolerReconnectionHandler;
        this.connectionPool = connectionPool;
    }

    @Override
    public String name() {
        return "mail spooler";
    }

    @Override
    public SimpleConnectionPool connectionPool() {
        return connectionPool;
    }

    /**
     * A spooler not running (not initialized yet, deactivated or disposed) does not consume the spool: nothing to
     * monitor.
     */
    @Override
    public List<String> queues() {
        if (spooler.isRunning()) {
            return ImmutableList.of(SPOOL_WORK_QUEUE);
        }
        return ImmutableList.of();
    }

    @Override
    public Publisher<Void> restart(Connection connection) {
        return spoolerReconnectionHandler.handleReconnection(connection);
    }
}
