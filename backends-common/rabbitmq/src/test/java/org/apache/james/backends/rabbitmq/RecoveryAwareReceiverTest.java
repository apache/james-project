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
import java.util.concurrent.atomic.AtomicReference;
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
import com.rabbitmq.client.impl.recovery.AutorecoveringChannel;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.rabbitmq.AcknowledgableDelivery;
import reactor.rabbitmq.ConsumeOptions;
import reactor.rabbitmq.Receiver;

class RecoveryAwareReceiverTest {
    private static final String RESTARTED_QUEUE = "restarted-queue";
    private static final String RECOVERED_QUEUE = "recovered-queue";
    private static final String ENDED_QUEUE = "ended-queue";
    private static final String ENDED_CONSUMER_TAG = "ended-consumer";
    private static final String SHARED_QUEUE = "shared-queue";
    private static final int PREFETCH = 10;
    private static final int MESSAGE_COUNT = 30;
    private static final Duration NETWORK_RECOVERY_INTERVAL = Duration.ofSeconds(2);

    @RegisterExtension
    static RabbitMQExtension rabbitMQExtension = RabbitMQExtension.singletonRabbitMQ()
        .isolationPolicy(RabbitMQExtension.IsolationPolicy.STRONG);

    private class QueueConsumer implements SimpleConnectionPool.ReconnectionHandler {
        private final String queue;
        private final Set<String> received = ConcurrentHashMap.newKeySet();
        private Receiver receiver;
        private Disposable subscription;

        QueueConsumer(String queue) {
            this.queue = queue;
        }

        void start() {
            receiver = new RecoveryAwareReceiver(connectionPool.getResilientConnection());
            subscription = receiver.consumeManualAck(queue, new ConsumeOptions().qos(PREFETCH))
                .subscribe(delivery -> {
                    received.add(new String(delivery.getBody(), UTF_8));
                    delivery.ack();
                });
        }

        void stop() {
            subscription.dispose();
            receiver.close();
        }

        /**
         * Restarts the consumer on the connection replacing a lost one, as the mail spooler and the event bus do.
         */
        @Override
        public Publisher<Void> handleReconnection(Connection connection) {
            return Mono.fromRunnable(() -> {
                stop();
                start();
            });
        }
    }

    private SimpleConnectionPool connectionPool;
    private QueueConsumer restartedConsumer;
    private QueueConsumer recoveredConsumer;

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
        restartedConsumer = new QueueConsumer(RESTARTED_QUEUE);
        recoveredConsumer = new QueueConsumer(RECOVERED_QUEUE);
        connectionPool.init(ImmutableSet.of(restartedConsumer));

        try (Channel channel = connectionPool.getResilientConnection().block().createChannel()) {
            channel.queueDeclare(RESTARTED_QUEUE, DURABLE, !EXCLUSIVE, !AUTO_DELETE, ImmutableMap.of());
            channel.queueDeclare(RECOVERED_QUEUE, DURABLE, !EXCLUSIVE, !AUTO_DELETE, ImmutableMap.of());
            channel.queueDeclare(ENDED_QUEUE, DURABLE, !EXCLUSIVE, !AUTO_DELETE, ImmutableMap.of());
            channel.queueDeclare(SHARED_QUEUE, DURABLE, !EXCLUSIVE, !AUTO_DELETE, ImmutableMap.of());
        }
        restartedConsumer.start();
        recoveredConsumer.start();
    }

    @AfterEach
    void tearDown() {
        rabbitMQExtension.getRabbitMQ().unpause();
        restartedConsumer.stop();
        recoveredConsumer.stop();
        connectionPool.close();
    }

    @Test
    void consumersRestartedOnANewConnectionShouldReceiveEveryMessageOnceTheLostConnectionRecovered() throws Exception {
        Connection newConnection = loseTheConnectionUntilItRecovers();

        try (Channel channel = newConnection.createChannel()) {
            publish(channel, RESTARTED_QUEUE);

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(restartedConsumer.received).hasSize(MESSAGE_COUNT));
            assertThat(channel.consumerCount(RESTARTED_QUEUE)).isEqualTo(1);
        }
    }

    @Test
    void consumersNotRestartedShouldKeepConsumingOnTheRecoveredConnection() throws Exception {
        Connection newConnection = loseTheConnectionUntilItRecovers();

        try (Channel channel = newConnection.createChannel()) {
            publish(channel, RECOVERED_QUEUE);

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(recoveredConsumer.received).hasSize(MESSAGE_COUNT));
        }
    }

    /**
     * The cancellation fails as when it reaches a recovered channel before the recovery of its consumer: the channel
     * left open would get the consumer back from the recovery.
     */
    @Test
    void disposedConsumersShouldLeaveNoOpenChannelWhenTheirCancellationFails() throws Exception {
        AtomicReference<Channel> consumerChannel = new AtomicReference<>();
        Receiver receiver = new RecoveryAwareReceiver(connectionPool.getResilientConnection());
        Disposable subscription = receiver.consumeManualAck(ENDED_QUEUE, new ConsumeOptions()
                .consumerTag(ENDED_CONSUMER_TAG)
                .channelCallback(consumerChannel::set))
            .subscribe();
        await().atMost(Duration.ofSeconds(10)).until(() -> consumerChannel.get() != null && consumerChannel.get().consumerCount(ENDED_QUEUE) == 1);
        ((AutorecoveringChannel) consumerChannel.get()).getDelegate().basicCancel(ENDED_CONSUMER_TAG);

        subscription.dispose();
        receiver.close();

        assertThat(consumerChannel.get().isOpen()).isFalse();
    }

    @Test
    void disposedAutoAckConsumersShouldLeaveNoOpenChannelWhenTheirCancellationFails() throws Exception {
        AtomicReference<Channel> consumerChannel = new AtomicReference<>();
        Receiver receiver = new RecoveryAwareReceiver(connectionPool.getResilientConnection());
        Disposable subscription = receiver.consumeAutoAck(ENDED_QUEUE, new ConsumeOptions()
                .consumerTag(ENDED_CONSUMER_TAG)
                .channelCallback(consumerChannel::set))
            .subscribe();
        await().atMost(Duration.ofSeconds(10)).until(() -> consumerChannel.get() != null && consumerChannel.get().consumerCount(ENDED_QUEUE) == 1);
        ((AutorecoveringChannel) consumerChannel.get()).getDelegate().basicCancel(ENDED_CONSUMER_TAG);

        subscription.dispose();
        receiver.close();

        assertThat(consumerChannel.get().isOpen()).isFalse();
    }

    @Test
    void endingASubscriptionShouldNotStopAnotherSubscriptionOfTheSameFlux() throws Exception {
        Receiver receiver = new RecoveryAwareReceiver(connectionPool.getResilientConnection());
        Set<String> received = ConcurrentHashMap.newKeySet();
        Flux<AcknowledgableDelivery> deliveries = receiver.consumeManualAck(SHARED_QUEUE, new ConsumeOptions().qos(PREFETCH));
        Disposable first = deliveries.subscribe();
        try (Channel channel = connectionPool.getResilientConnection().block().createChannel()) {
            await().atMost(Duration.ofSeconds(10)).until(() -> channel.consumerCount(SHARED_QUEUE) == 1);
            Disposable second = deliveries.subscribe(delivery -> {
                received.add(new String(delivery.getBody(), UTF_8));
                delivery.ack();
            });
            await().atMost(Duration.ofSeconds(10)).until(() -> channel.consumerCount(SHARED_QUEUE) == 2);

            first.dispose();
            publish(channel, SHARED_QUEUE);

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(received).hasSize(MESSAGE_COUNT));
            second.dispose();
        } finally {
            receiver.close();
        }
    }

    /**
     * The broker is paused until the connection misses its heartbeats, then the pool replaces the lost connection while
     * its driver still recovers it.
     */
    private Connection loseTheConnectionUntilItRecovers() throws InterruptedException {
        Connection lostConnection = connectionPool.getResilientConnection().block();
        rabbitMQExtension.getRabbitMQ().pause();
        await().atMost(Duration.ofSeconds(30)).until(() -> !lostConnection.isOpen());
        rabbitMQExtension.getRabbitMQ().unpause();

        Connection newConnection = connectionPool.getResilientConnection().block();
        // The driver of the lost connection retries its recovery every network recovery interval
        Thread.sleep(NETWORK_RECOVERY_INTERVAL.multipliedBy(3).toMillis());
        return newConnection;
    }

    private void publish(Channel channel, String queue) {
        IntStream.range(0, MESSAGE_COUNT)
            .forEach(i -> {
                try {
                    channel.basicPublish("", queue, null, String.valueOf(i).getBytes(UTF_8));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
    }
}
