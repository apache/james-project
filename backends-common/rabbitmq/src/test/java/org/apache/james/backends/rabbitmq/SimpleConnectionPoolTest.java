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

package org.apache.james.backends.rabbitmq;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.james.backends.rabbitmq.Constants.AUTO_DELETE;
import static org.apache.james.backends.rabbitmq.Constants.DURABLE;
import static org.apache.james.backends.rabbitmq.Constants.EXCLUSIVE;
import static org.apache.james.backends.rabbitmq.RabbitMQFixture.DEFAULT_MANAGEMENT_CREDENTIAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.reactivestreams.Publisher;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;

import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.rabbitmq.ConsumeOptions;
import reactor.rabbitmq.RabbitFlux;
import reactor.rabbitmq.Receiver;
import reactor.rabbitmq.ReceiverOptions;

class SimpleConnectionPoolTest {
    private static final String QUEUE = "simple-connection-pool-queue";
    private static final int PREFETCH = 10;
    private static final int MESSAGE_COUNT = 30;
    private static final Duration NETWORK_RECOVERY_INTERVAL = Duration.ofSeconds(2);

    @RegisterExtension
    static RabbitMQExtension rabbitMQExtension = RabbitMQExtension.singletonRabbitMQ()
        .isolationPolicy(RabbitMQExtension.IsolationPolicy.STRONG);

    /**
     * Restarts its consumer on the connection replacing a lost one, as the mail spooler and the event bus do.
     */
    private class RestartingConsumer implements SimpleConnectionPool.ReconnectionHandler {
        private final Set<String> received = ConcurrentHashMap.newKeySet();
        private Receiver receiver;
        private Disposable subscription;

        void start() {
            receiver = RabbitFlux.createReceiver(new ReceiverOptions().connectionMono(connectionPool.getResilientConnection()));
            subscription = receiver.consumeManualAck(QUEUE, new ConsumeOptions().qos(PREFETCH))
                .subscribe(delivery -> {
                    received.add(new String(delivery.getBody(), UTF_8));
                    delivery.ack();
                });
        }

        void stop() {
            subscription.dispose();
            receiver.close();
        }

        @Override
        public Publisher<Void> handleReconnection(Connection connection) {
            return Mono.fromRunnable(() -> {
                stop();
                start();
            });
        }
    }

    private SimpleConnectionPool connectionPool;
    private RestartingConsumer consumer;

    @BeforeEach
    void setUp() throws Exception {
        DockerRabbitMQ rabbitMQ = rabbitMQExtension.getRabbitMQ();
        RabbitMQConfiguration configuration = RabbitMQConfiguration.builder()
            .amqpUri(URI.create(rabbitMQ.amqpUri() + "?heartbeat=1"))
            .managementUri(rabbitMQ.managementUri())
            .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
            .networkRecoveryIntervalInMs((int) NETWORK_RECOVERY_INTERVAL.toMillis())
            .build();
        connectionPool = new SimpleConnectionPool(new RabbitMQConnectionFactory(configuration), SimpleConnectionPool.Configuration.DEFAULT);
        consumer = new RestartingConsumer();
        connectionPool.init(ImmutableSet.of(consumer));

        try (Channel channel = connectionPool.getResilientConnection().block().createChannel()) {
            channel.queueDeclare(QUEUE, DURABLE, !EXCLUSIVE, !AUTO_DELETE, ImmutableMap.of());
        }
        consumer.start();
    }

    @AfterEach
    void tearDown() {
        rabbitMQExtension.getRabbitMQ().unpause();
        consumer.stop();
        connectionPool.close();
    }

    @Test
    void consumersRestartedOnANewConnectionShouldReceiveEveryMessageOnceTheLostConnectionCouldRecover() throws Exception {
        Connection lostConnection = connectionPool.getResilientConnection().block();
        rabbitMQExtension.getRabbitMQ().pause();
        await().atMost(Duration.ofSeconds(30)).until(() -> !lostConnection.isOpen());
        rabbitMQExtension.getRabbitMQ().unpause();

        Connection newConnection = connectionPool.getResilientConnection().block();
        // The driver of the lost connection retries its recovery every network recovery interval
        Thread.sleep(NETWORK_RECOVERY_INTERVAL.multipliedBy(3).toMillis());

        try (Channel channel = newConnection.createChannel()) {
            IntStream.range(0, MESSAGE_COUNT)
                .forEach(i -> publish(channel, String.valueOf(i)));

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(consumer.received).hasSize(MESSAGE_COUNT));
            assertThat(channel.consumerCount(QUEUE)).isEqualTo(1);
        }
    }

    private void publish(Channel channel, String body) {
        try {
            channel.basicPublish("", QUEUE, null, body.getBytes(UTF_8));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
