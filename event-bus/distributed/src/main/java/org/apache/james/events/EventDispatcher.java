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

package org.apache.james.events;

import static com.rabbitmq.client.MessageProperties.PERSISTENT_TEXT_PLAIN;
import static org.apache.james.backends.rabbitmq.Constants.AUTO_DELETE;
import static org.apache.james.backends.rabbitmq.Constants.DIRECT_EXCHANGE;
import static org.apache.james.backends.rabbitmq.Constants.DURABLE;
import static org.apache.james.backends.rabbitmq.Constants.EMPTY_ROUTING_KEY;
import static org.apache.james.backends.rabbitmq.Constants.EXCLUSIVE;
import static org.apache.james.backends.rabbitmq.Constants.evaluateAutoDelete;
import static org.apache.james.backends.rabbitmq.Constants.evaluateDurable;
import static org.apache.james.backends.rabbitmq.Constants.evaluateExclusive;
import static org.apache.james.events.RabbitMQEventBus.EVENT_BUS_ID;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.apache.james.backends.rabbitmq.RabbitMQConfiguration;
import org.apache.james.events.RoutingKeyConverter.RoutingKey;
import org.apache.james.util.MDCBuilder;
import org.apache.james.util.MDCStructuredLogger;
import org.apache.james.util.StructuredLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.rabbitmq.client.AMQP;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.rabbitmq.BindingSpecification;
import reactor.rabbitmq.ExchangeSpecification;
import reactor.rabbitmq.OutboundMessage;
import reactor.rabbitmq.Sender;
import reactor.util.function.Tuples;
import reactor.util.retry.Retry;

public class EventDispatcher {
    private static final Logger LOGGER = LoggerFactory.getLogger(EventDispatcher.class);
    private static final boolean REDELIVERY = true;

    private final NamingStrategy namingStrategy;
    private final EventSerializer eventSerializer;
    private final Sender sender;
    private final LocalListenerRegistry localListenerRegistry;
    private final AMQP.BasicProperties basicProperties;
    private final ListenerExecutor listenerExecutor;
    private final EventDeadLetters deadLetters;
    private final RabbitMQConfiguration configuration;
    private final GroupRegistrationHandler groupRegistrationHandler;

    private final DispatchingFailureGroup dispatchingFailureGroup;

    EventDispatcher(NamingStrategy namingStrategy, EventBusId eventBusId, EventSerializer eventSerializer, Sender sender,
                    LocalListenerRegistry localListenerRegistry,
                    ListenerExecutor listenerExecutor,
                    EventDeadLetters deadLetters, RabbitMQConfiguration configuration,
                    GroupRegistrationHandler groupRegistrationHandler) {
        this.namingStrategy = namingStrategy;
        this.eventSerializer = eventSerializer;
        this.sender = sender;
        this.localListenerRegistry = localListenerRegistry;
        this.basicProperties = new AMQP.BasicProperties.Builder()
            .headers(ImmutableMap.of(EVENT_BUS_ID, eventBusId.asString()))
            .deliveryMode(PERSISTENT_TEXT_PLAIN.getDeliveryMode())
            .priority(PERSISTENT_TEXT_PLAIN.getPriority())
            .contentType(PERSISTENT_TEXT_PLAIN.getContentType())
            .build();
        this.listenerExecutor = listenerExecutor;
        this.deadLetters = deadLetters;
        this.configuration = configuration;
        this.groupRegistrationHandler = groupRegistrationHandler;
        this.dispatchingFailureGroup = new DispatchingFailureGroup(namingStrategy.getEventBusName());
    }

    void start() {
        Flux.concat(
            sender.declareExchange(ExchangeSpecification.exchange(namingStrategy.exchange())
                .durable(DURABLE)
                .type(DIRECT_EXCHANGE)),
            sender.declareExchange(ExchangeSpecification.exchange(namingStrategy.deadLetterExchange())
                .durable(DURABLE)
                .type(DIRECT_EXCHANGE)),
            sender.declareQueue(namingStrategy.deadLetterQueue()
                .durable(evaluateDurable(DURABLE, configuration.isQuorumQueuesUsed()))
                .exclusive(evaluateExclusive(!EXCLUSIVE, configuration.isQuorumQueuesUsed()))
                .autoDelete(evaluateAutoDelete(!AUTO_DELETE, configuration.isQuorumQueuesUsed()))
                .arguments(configuration.workQueueArgumentsBuilder()
                    .build())),
            sender.bind(BindingSpecification.binding()
                .exchange(namingStrategy.deadLetterExchange())
                .queue(namingStrategy.deadLetterQueue().getName())
                .routingKey(EMPTY_ROUTING_KEY)))
            .then()
            .block();
    }

    Mono<Void> dispatch(Event event, Set<RegistrationKey> keys) {
        return Flux
            .concat(
                dispatchToLocalListeners(event, keys),
                dispatchToRemoteListeners(event, keys))
            .doOnError(throwable -> LOGGER.error("error while dispatching event", throwable))
            .then();
    }

    /**
     * Dispatches again an event of the dispatching failure dead letters to the remote groups. When it still can not be
     * dispatched, it fails without being stored again: the original dead letter is kept.
     */
    Mono<Void> reDispatch(Event event) {
        return dispatchToRemoteListeners(event, ImmutableSet.of(), REDELIVERY)
            .doOnError(throwable -> LOGGER.error("error while dispatching event", throwable));
    }

    Mono<Void> dispatch(Collection<EventBus.EventWithRegistrationKey> events) {
        return Flux
            .concat(
                Flux.fromIterable(events)
                    .concatMap(e -> dispatchToLocalListeners(e.event(), e.keys()))
                    .then(),
                dispatchToRemoteListeners(events))
            .doOnError(throwable -> LOGGER.error("error while dispatching event", throwable))
            .then();
    }

    private Mono<Void> dispatchToLocalListeners(Event event, Set<RegistrationKey> keys) {
        return Flux.fromIterable(keys)
            .flatMap(key -> Flux.fromIterable(localListenerRegistry.getLocalListeners(key))
                .map(listener -> Tuples.of(key, listener)), EventBus.DEFAULT_MAX_CONCURRENCY)
            .filter(pair -> pair.getT2().getExecutionMode() == EventListener.ExecutionMode.SYNCHRONOUS)
            .flatMap(pair -> executeListener(event, pair.getT2(), pair.getT1()), EventBus.DEFAULT_MAX_CONCURRENCY)
            .then();
    }

    private Mono<Void> executeListener(Event event, EventListener.ReactiveEventListener listener, RegistrationKey registrationKey) {
        return listenerExecutor.execute(listener,
                    MDCBuilder.create()
                        .addToContext(EventBus.StructuredLoggingFields.REGISTRATION_KEY, registrationKey.asString()),
                    event)
            .onErrorResume(e -> {
                structuredLogger(event, ImmutableSet.of(registrationKey))
                    .log(logger -> logger.error("Exception happens when dispatching event", e));
                return Mono.empty();
            });
    }

    private StructuredLogger structuredLogger(Event event, Set<RegistrationKey> keys) {
        return MDCStructuredLogger.forLogger(LOGGER)
            .field(EventBus.StructuredLoggingFields.EVENT_ID, event.getEventId().getId().toString())
            .field(EventBus.StructuredLoggingFields.EVENT_CLASS, event.getClass().getCanonicalName())
            .field(EventBus.StructuredLoggingFields.USER, event.getUsername().asString())
            .field(EventBus.StructuredLoggingFields.REGISTRATION_KEYS, keys.toString());
    }

    private Mono<Void> dispatchToRemoteListeners(Event event, Set<RegistrationKey> keys) {
        return dispatchToRemoteListeners(event, keys, !REDELIVERY);
    }

    private Mono<Void> dispatchToRemoteListeners(Event event, Set<RegistrationKey> keys, boolean redelivery) {
        return Mono.fromCallable(() -> serializeFittingParts(event))
            .flatMap(fittingParts -> fittingParts
                // A part failing to be published must not prevent the following ones from being published or dead-lettered
                .map(parts -> Flux.fromIterable(parts)
                    .concatMapDelayError(part -> Mono.zipDelayError(
                            remoteGroupsDispatch(part.serializedEvent(), part.event(), redelivery),
                            remoteKeysDispatch(part.serializedEvent(), keys))
                        .then())
                    .then())
                .orElseGet(() -> handleOversizedEvent(event, keys, redelivery)));
    }

    private record SerializedPart(Event event, byte[] serializedEvent) {

    }

    /**
     * @return the event, or the parts it was split into, serialized, when every one of them fits event.bus.max.message.size.
     * Nothing is published before knowing that the whole event can be.
     */
    private Optional<List<SerializedPart>> serializeFittingParts(Event event) {
        byte[] serializedEvent = serializeEvent(event);
        if (!exceedsMaxMessageSize(serializedEvent)) {
            return Optional.of(ImmutableList.of(new SerializedPart(event, serializedEvent)));
        }
        Optional<List<Event>> parts = event.splitInHalf();
        if (parts.isEmpty()) {
            return Optional.empty();
        }
        ImmutableList.Builder<SerializedPart> result = ImmutableList.builder();
        for (Event part : parts.get()) {
            Optional<List<SerializedPart>> serializedParts = serializeFittingParts(part);
            if (serializedParts.isEmpty()) {
                return Optional.empty();
            }
            result.addAll(serializedParts.get());
        }
        return Optional.of(result.build());
    }

    private Mono<Void> handleOversizedEvent(Event event, Set<RegistrationKey> keys, boolean redelivery) {
        IllegalStateException error = new IllegalStateException(String.format(
            "Event %s does not fit, even split, the %d bytes allowed by event.bus.max.message.size: it is not dispatched to remote listeners",
            event.getEventId().getId(), configuration.getEventBusMaxMessageSizeInBytes()));
        structuredLogger(event, keys)
            .log(logger -> logger.error("Can not dispatch event to remote listeners", error));
        if (shouldSkipGroupsDispatch()) {
            return Mono.empty();
        }
        if (redelivery) {
            // The dead letter being redelivered is kept
            return Mono.error(error);
        }
        return deadLetters.store(dispatchingFailureGroup, event)
            .then(propagateErrorIfNeeded(error));
    }

    private boolean exceedsMaxMessageSize(byte[] serializedEvent) {
        return serializedEvent.length > configuration.getEventBusMaxMessageSizeInBytes();
    }

    private Mono<Void> dispatchToRemoteListeners(Collection<EventBus.EventWithRegistrationKey> events) {
        ImmutableList<Event> underlyingEvents = events.stream()
            .map(EventBus.EventWithRegistrationKey::event)
            .collect(ImmutableList.toImmutableList());

        ImmutableSet<RegistrationKey> keys = events.stream()
            .flatMap(event -> event.keys().stream())
            .collect(ImmutableSet.toImmutableSet());

        return Mono.fromCallable(() -> serializeEvents(underlyingEvents))
            .flatMap(serializedEvent -> {
                if (exceedsMaxMessageSize(serializedEvent)) {
                    return Flux.fromIterable(events)
                        .concatMapDelayError(event -> dispatchToRemoteListeners(event.event(), event.keys()))
                        .then();
                }
                return Mono.zipDelayError(
                    remoteGroupsDispatch(serializedEvent, underlyingEvents),
                    remoteKeysDispatch(serializedEvent, keys))
                    .then();
            });
    }

    private Mono<Void> remoteGroupsDispatch(byte[] serializedEvent, Event event, boolean redelivery) {
        if (shouldSkipGroupsDispatch()) {
            return Mono.empty();
        }
        if (redelivery) {
            return remoteDispatchWithAcks(serializedEvent)
                .doOnError(ex -> LOGGER.error(
                    "cannot redeliver event of type '{}' belonging '{}' with id '{}' to remote groups, it stays in dead letter",
                    event.getClass().getSimpleName(),
                    event.getUsername().asString(),
                    event.getEventId().getId(),
                    ex));
        }
        return remoteDispatchWithAcks(serializedEvent)
            .doOnError(ex -> LOGGER.error(
                "cannot dispatch event of type '{}' belonging '{}' with id '{}' to remote groups, store it into dead letter",
                event.getClass().getSimpleName(),
                event.getUsername().asString(),
                event.getEventId().getId(),
                ex))
            .onErrorResume(ex -> deadLetters.store(dispatchingFailureGroup, event)
                .then(propagateErrorIfNeeded(ex)));
    }

    private Mono<Void> remoteGroupsDispatch(byte[] serializedEvent, List<Event> events) {
        if (shouldSkipGroupsDispatch()) {
            return Mono.empty();
        }
        return remoteDispatchWithAcks(serializedEvent)
            .onErrorResume(ex -> Flux.fromIterable(events)
                .concatMap(event -> {
                    LOGGER.error(
                        "cannot dispatch event of type '{}' belonging '{}' with id '{}' to remote groups, store it into dead letter",
                        event.getClass().getSimpleName(),
                        event.getUsername().asString(),
                        event.getEventId().getId(),
                        ex);
                    return deadLetters.store(dispatchingFailureGroup, event);
                })
                .then(propagateErrorIfNeeded(ex)));
    }

    private boolean shouldSkipGroupsDispatch() {
        return !configuration.eventBusPublishOnNoGroups()
            && groupRegistrationHandler.registeredGroups().isEmpty();
    }

    private Mono<Void> propagateErrorIfNeeded(Throwable throwable) {
        if (configuration.eventBusPropagateDispatchError()) {
            return Mono.error(throwable);
        }
        return Mono.empty();
    }

    private Mono<Void> remoteKeysDispatch(byte[] serializedEvent, Set<RegistrationKey> keys) {
        return remoteDispatch(serializedEvent,
            keys.stream()
                .map(RoutingKey::of)
                .collect(ImmutableList.toImmutableList()));
    }

    private Mono<Void> remoteDispatch(byte[] serializedEvent, Collection<RoutingKey> routingKeys) {
        if (routingKeys.isEmpty()) {
            return Mono.empty();
        }
        return sender.send(toMessages(serializedEvent, routingKeys));
    }

    private Mono<Void> remoteDispatchWithAcks(byte[] serializedEvent) {
        if (configuration.isEventBusPublishConfirmEnabled()) {
            return Mono.from(sender.sendWithPublishConfirms(Mono.just(toMessage(serializedEvent, RoutingKey.empty())))
                .subscribeOn(Schedulers.boundedElastic())) // channel.confirmSelect is synchronous
                .filter(outboundMessageResult -> !outboundMessageResult.isAck())
                .handle((result, sink) -> sink.error(new Exception("Publish was not acked")))
                .retryWhen(Retry.backoff(2, Duration.ofMillis(100)))
                .then();
        } else {
            return sender.send(Mono.just(toMessage(serializedEvent, RoutingKey.empty())));
        }
    }

    private Flux<OutboundMessage> toMessages(byte[] serializedEvent, Collection<RoutingKey> routingKeys) {
        return Flux.fromIterable(routingKeys)
                .map(routingKey -> toMessage(serializedEvent, routingKey));
    }

    private OutboundMessage toMessage(byte[] serializedEvent, RoutingKey routingKey) {
        return new OutboundMessage(namingStrategy.exchange(), routingKey.asString(), basicProperties, serializedEvent);
    }

    private byte[] serializeEvent(Event event) {
        return eventSerializer.toJsonBytes(event)
            .jsonBytes();
    }

    private byte[] serializeEvents(Collection<Event> event) {
        return eventSerializer.toJsonBytes(event)
            .jsonBytes();
    }
}
