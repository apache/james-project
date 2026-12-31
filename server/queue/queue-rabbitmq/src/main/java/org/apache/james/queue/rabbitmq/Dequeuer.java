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

package org.apache.james.queue.rabbitmq;

import static org.apache.james.queue.api.MailQueue.DEQUEUED_METRIC_NAME_PREFIX;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.apache.james.backends.rabbitmq.ReceiverProvider;
import org.apache.james.blob.api.ObjectNotFoundException;
import org.apache.james.lifecycle.api.LifecycleUtil;
import org.apache.james.metrics.api.Metric;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.queue.api.MailQueue;
import org.apache.james.queue.api.MailQueueFactory;
import org.apache.james.queue.rabbitmq.view.api.DeleteCondition;
import org.apache.james.queue.rabbitmq.view.api.MailQueueView;
import org.apache.james.queue.rabbitmq.view.cassandra.CassandraMailQueueBrowser;
import org.apache.james.util.ReactorUtils;
import org.apache.mailet.Mail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.consumers.ThrowingConsumer;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.rabbitmq.AcknowledgableDelivery;
import reactor.rabbitmq.ConsumeOptions;
import reactor.rabbitmq.Receiver;

class Dequeuer {
    private static final Logger LOGGER = LoggerFactory.getLogger(Dequeuer.class);
    private static final boolean REQUEUE = true;
    // JAMES-3955 RabbitMQ handles timeout by closing channels thus
    // causing event consumption to halt. We thus need to handle timeout beforehand.
    private static final Duration TIMEOUT = Duration.ofMinutes(15);

    private static class RabbitMQMailQueueItem implements MailQueue.MailQueueItem {
        private enum State {
            LOADED,
            CLAIMED,
            RELEASED
        }

        private final Consumer<CompletionStatus> ack;
        private final EnqueueId enqueueId;
        private final Mail mail;
        private final AtomicReference<State> state = new AtomicReference<>(State.LOADED);

        private RabbitMQMailQueueItem(Consumer<CompletionStatus> ack, MailWithEnqueueId mailWithEnqueueId) {
            this.ack = ack;
            this.enqueueId = mailWithEnqueueId.getEnqueueId();
            this.mail = mailWithEnqueueId.getMail();
        }

        @Override
        public Mail getMail() {
            return mail;
        }

        public EnqueueId getEnqueueId() {
            return enqueueId;
        }

        @Override
        public void done(CompletionStatus success) {
            ack.accept(success);
        }

        /**
         * Claims the item for emission or completion (done), in which case it is no longer released by the dequeuer.
         *
         * @return false if the item had already been released and must not be used anymore
         */
        boolean claim() {
            return state.compareAndExchange(State.LOADED, State.CLAIMED) != State.RELEASED;
        }

        /**
         * Disposes the mail unless the item had been claimed.
         */
        void release() {
            if (state.compareAndSet(State.LOADED, State.RELEASED)) {
                LifecycleUtil.dispose(mail);
            }
        }

        /**
         * Disposes the mail of an item dropped by an operator: claimed or not, it will never reach the consumer.
         */
        void discard() {
            if (state.getAndSet(State.RELEASED) != State.RELEASED) {
                LifecycleUtil.dispose(mail);
            }
        }
    }

    /**
     * Loaded items not yet taken for emission, released (disposed) when the dequeue flux terminates or is cancelled.
     */
    private static class LoadedItems {
        private final Set<RabbitMQMailQueueItem> items = new HashSet<>();
        private boolean released = false;

        void register(RabbitMQMailQueueItem item) {
            synchronized (this) {
                if (!released) {
                    items.add(item);
                    return;
                }
            }
            // Loaded after the dequeue flux was cancelled
            item.release();
        }

        synchronized boolean take(RabbitMQMailQueueItem item) {
            return items.remove(item);
        }

        void release() {
            List<RabbitMQMailQueueItem> toDispose;
            synchronized (this) {
                released = true;
                toDispose = new ArrayList<>(items);
                items.clear();
            }
            toDispose.forEach(RabbitMQMailQueueItem::release);
        }
    }

    private final MailLoader mailLoader;
    private final Metric dequeueMetric;
    private final MailReferenceSerializer mailReferenceSerializer;
    private final MailQueueView<CassandraMailQueueBrowser.CassandraMailQueueItemView> mailQueueView;
    private final MailQueueFactory.PrefetchCount prefetchCount;
    private final ReceiverProvider receiverProvider;
    private final MailQueueName name;

    Dequeuer(MailQueueName name, ReceiverProvider receiverProvider, MailLoader mailLoader,
             MailReferenceSerializer serializer, MetricFactory metricFactory,
             MailQueueView<CassandraMailQueueBrowser.CassandraMailQueueItemView> mailQueueView, MailQueueFactory.PrefetchCount prefetchCount) {
        this.mailLoader = mailLoader;
        this.mailReferenceSerializer = serializer;
        this.mailQueueView = mailQueueView;
        this.dequeueMetric = metricFactory.generate(DEQUEUED_METRIC_NAME_PREFIX + name.asString());
        this.receiverProvider = receiverProvider;
        this.prefetchCount = prefetchCount;
        this.name = name;
    }

    Flux<? extends MailQueue.MailQueueItem> deQueue() {
        return Flux.defer(() -> {
            // Loaded mails hold temporary files. Those buffered by flatMapSequential / concatMap are silently dropped upon
            // cancellation (eg spooler restart) and need to be released. Unacknowledged deliveries are redelivered.
            LoadedItems loadedItems = new LoadedItems();
            return Flux.using(receiverProvider::createReceiver,
                    receiver -> receiver.consumeManualAck(this.name.toWorkQueueName().asString(), new ConsumeOptions().qos(this.prefetchCount.asInt())),
                    Receiver::close)
                .filter(getResponse -> getResponse.getBody() != null)
                .flatMapSequential(response -> loadItem(response, loadedItems))
                // Taken upon subscription: until then a cancellation still releases the item through loadedItems
                .concatMap(item -> Mono.defer(() -> {
                    if (loadedItems.take(item)) {
                        return filterIfDeleted(item);
                    }
                    return Mono.empty();
                }))
                // Safety net for items dropped by operators supporting discard (eg concatMap)
                .doOnDiscard(RabbitMQMailQueueItem.class, RabbitMQMailQueueItem::discard)
                .doFinally(signal -> loadedItems.release());
        });
    }

    private Mono<RabbitMQMailQueueItem> filterIfDeleted(RabbitMQMailQueueItem item) {
        // A cancellation releases the item unless it was claimed for emission or completion (done disposes the mail)
        return mailQueueView.isPresent(item.getEnqueueId())
            .<RabbitMQMailQueueItem>handle((isPresent, sink) -> {
                if (!item.claim()) {
                    sink.complete();
                } else if (isPresent) {
                    sink.next(item);
                } else {
                    item.done(MailQueue.MailQueueItem.CompletionStatus.SUCCESS);
                    sink.complete();
                }
            })
            .onErrorResume(e -> Mono.fromRunnable(() -> {
                LOGGER.error("Failure to see if {} was deleted", item.enqueueId.asUUID(), e);
                if (item.claim()) {
                    item.done(MailQueue.MailQueueItem.CompletionStatus.RETRY);
                }
            })
                .subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER)
                .then(Mono.error(e)))
            .doOnCancel(item::release);
    }

    private Mono<RabbitMQMailQueueItem> loadItem(AcknowledgableDelivery response, LoadedItems loadedItems) {
        return loadMail(response)
            .timeout(TIMEOUT)
            .map(mailWithEnqueueId -> new RabbitMQMailQueueItem(ack(response, mailWithEnqueueId), mailWithEnqueueId))
            // Registered before timeout as it drops (without discarding) values emitted after a cancellation
            .doOnNext(loadedItems::register)
            .onErrorResume(e -> {
                LOGGER.error("Failed to load email, requeue corresponding message", e);
                response.nack(REQUEUE);
                return Mono.empty();
            });
    }

    private ThrowingConsumer<MailQueue.MailQueueItem.CompletionStatus> ack(AcknowledgableDelivery response, MailWithEnqueueId mailWithEnqueueId) {
        return success -> {
            switch (success) {
                case SUCCESS:
                    dequeueMetric.increment();
                    response.ack();
                    Mono.from(mailQueueView.delete(DeleteCondition.withEnqueueId(mailWithEnqueueId.getEnqueueId(), mailWithEnqueueId.getBlobIds()))).block();
                    LifecycleUtil.dispose(mailWithEnqueueId.getMail());
                    break;
                case RETRY:
                    response.nack(REQUEUE);
                    LifecycleUtil.dispose(mailWithEnqueueId.getMail());
                    break;
                case REJECT:
                    response.nack(!REQUEUE);
                    LifecycleUtil.dispose(mailWithEnqueueId.getMail());
                    break;
            }
        };
    }

    private Mono<MailWithEnqueueId> loadMail(AcknowledgableDelivery delivery) {
        return toMailReference(delivery)
            .flatMap(reference -> mailLoader.load(reference)
                .onErrorResume(ObjectNotFoundException.class, e -> {
                    LOGGER.error("Fail to load mail {} with enqueueId {} as underlying blobs do not exist. Discarding this message to prevent an infinite loop.", reference.getName(), reference.getEnqueueId(), e);
                    delivery.nack(!REQUEUE);
                    return Mono.empty();
                })
                .onErrorResume(e -> {
                    LOGGER.error("Fail to load mail {} with enqueueId {}", reference.getName(), reference.getEnqueueId(), e);
                    delivery.nack(REQUEUE);
                    return Mono.empty();
                }));
    }

    private Mono<MailReferenceDTO> toMailReference(AcknowledgableDelivery delivery) {
        return Mono.fromCallable(delivery::getBody)
            .handle((bytes, sink) -> {
                try {
                    sink.next(mailReferenceSerializer.read(bytes));
                } catch (Exception e) {
                    LOGGER.error("Fail to deserialize MailReferenceDTO. Discarding this message to prevent an infinite loop.", e);
                    delivery.nack(!REQUEUE);
                    sink.complete();
                }
            });
    }
}
