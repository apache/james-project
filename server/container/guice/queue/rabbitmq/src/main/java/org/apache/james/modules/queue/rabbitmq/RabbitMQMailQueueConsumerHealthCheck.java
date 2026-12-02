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

import jakarta.inject.Inject;

import org.apache.james.backends.rabbitmq.SimpleConnectionPool;
import org.apache.james.core.healthcheck.ComponentName;
import org.apache.james.core.healthcheck.HealthCheck;
import org.apache.james.core.healthcheck.Result;
import org.apache.james.mailetcontainer.impl.JamesMailSpooler;
import org.apache.james.queue.api.MailQueueFactory;
import org.apache.james.queue.rabbitmq.MailQueueName;

import com.github.fge.lambdas.Throwing;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Monitors the consumers of the spool mail queue, restarted with the spooler.
 *
 * Other mail queues are not monitored: their consumers, if any, are not owned by the spooler (eg RemoteDelivery
 * outgoing queues) and restarting the spooler would not bring them back. A spooler that is not running (not
 * initialized yet, deactivated or disposed) does not consume the spool: nothing is monitored.
 */
public class RabbitMQMailQueueConsumerHealthCheck implements HealthCheck {
    public static final ComponentName COMPONENT_NAME = new ComponentName("RabbitMQMailQueueConsumersHealthCheck");
    public static final ComponentName COMPONENT = new ComponentName("MailQueueConsumers");
    private static final String SPOOL_WORK_QUEUE = MailQueueName.workQueueName(MailQueueFactory.SPOOL);

    private final JamesMailSpooler spooler;
    private final SpoolerReconnectionHandler spoolerReconnectionHandler;
    private final SimpleConnectionPool connectionPool;

    @Inject
    public RabbitMQMailQueueConsumerHealthCheck(JamesMailSpooler spooler, SpoolerReconnectionHandler spoolerReconnectionHandler,
                                                SimpleConnectionPool connectionPool) {
        this.spooler = spooler;
        this.spoolerReconnectionHandler = spoolerReconnectionHandler;
        this.connectionPool = connectionPool;
    }

    @Override
    public ComponentName componentName() {
        return COMPONENT_NAME;
    }

    @Override
    public Mono<Result> check() {
        if (!spooler.isRunning()) {
            return Mono.just(Result.healthy(COMPONENT));
        }
        return connectionPool.getResilientConnection()
            .flatMap(connection -> Mono.using(connection::createChannel,
                channel -> check(connection, channel),
                Throwing.consumer(Channel::close)))
            .subscribeOn(Schedulers.boundedElastic());
    }

    private Mono<Result> check(Connection connection, Channel channel) {
        return Mono.fromCallable(() -> channel.consumerCount(SPOOL_WORK_QUEUE))
            .flatMap(consumerCount -> {
                if (consumerCount == 0) {
                    return Mono.from(spoolerReconnectionHandler.handleReconnection(connection))
                        .thenReturn(Result.degraded(COMPONENT, "No consumers for the mail spooler"));
                }
                return Mono.just(Result.healthy(COMPONENT));
            });
    }
}
