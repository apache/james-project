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

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.rabbitmq.AcknowledgableDelivery;
import reactor.rabbitmq.ConsumeOptions;
import reactor.rabbitmq.Receiver;
import reactor.rabbitmq.ReceiverOptions;

/**
 * A {@link Receiver} whose consumers, once disposed, do not come back with the automatic recovery of their connection.
 *
 * {@link Receiver} leaves a consumer recorded for the automatic recovery of its connection when it cannot cancel it: its
 * channel is closed while the connection recovers, or the recovered channel does not know the consumer yet. The recovery
 * then brings it back with no subscriber, and it holds a prefetch of messages that are never acknowledged. Each consumer
 * has its own channel: aborting it once the consumer ends removes the consumer from the recovery.
 */
public class RecoveryAwareReceiver extends Receiver {
    private static final Logger LOGGER = LoggerFactory.getLogger(RecoveryAwareReceiver.class);

    public RecoveryAwareReceiver(Mono<? extends Connection> connectionMono) {
        super(new ReceiverOptions().connectionMono(connectionMono));
    }

    @Override
    public Flux<AcknowledgableDelivery> consumeManualAck(String queue, ConsumeOptions options) {
        return Flux.defer(() -> {
            AtomicReference<Channel> channel = new AtomicReference<>();
            return super.consumeManualAck(queue, withChannelRecorder(options, channel))
                .doFinally(signal -> Optional.ofNullable(channel.get()).ifPresent(this::abort));
        });
    }

    private ConsumeOptions withChannelRecorder(ConsumeOptions options, AtomicReference<Channel> channel) {
        // ConsumeOptions has no copy method: this list follows its fields
        return new ConsumeOptions()
            .qos(options.getQos())
            .consumerTag(options.getConsumerTag())
            .overflowStrategy(options.getOverflowStrategy())
            .hookBeforeEmitBiFunction(options.getHookBeforeEmitBiFunction())
            .stopConsumingBiFunction(options.getStopConsumingBiFunction())
            .exceptionHandler(options.getExceptionHandler())
            .arguments(options.getArguments())
            .channelCallback(consumerChannel -> {
                channel.set(consumerChannel);
                Optional.ofNullable(options.getChannelCallback())
                    .ifPresent(callback -> callback.accept(consumerChannel));
            });
    }

    private void abort(Channel channel) {
        try {
            channel.abort();
        } catch (IOException e) {
            LOGGER.warn("Error while aborting the channel of a disposed consumer", e);
        }
    }
}
