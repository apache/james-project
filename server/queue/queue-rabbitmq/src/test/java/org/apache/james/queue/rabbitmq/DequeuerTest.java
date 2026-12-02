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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.james.backends.rabbitmq.ReceiverProvider;
import org.apache.james.lifecycle.api.Disposable;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.queue.api.MailQueue;
import org.apache.james.queue.api.MailQueueFactory;
import org.apache.james.queue.rabbitmq.view.api.MailQueueView;
import org.apache.mailet.Mail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.rabbitmq.AcknowledgableDelivery;
import reactor.rabbitmq.ConsumeOptions;
import reactor.rabbitmq.Receiver;

class DequeuerTest {
    private MailLoader mailLoader;
    private MailReferenceSerializer serializer;
    private MailQueueView mailQueueView;
    private Receiver receiver;
    private Dequeuer testee;

    @BeforeEach
    void setUp() {
        mailLoader = mock(MailLoader.class);
        serializer = mock(MailReferenceSerializer.class);
        mailQueueView = mock(MailQueueView.class);
        receiver = mock(Receiver.class);
        ReceiverProvider receiverProvider = () -> receiver;
        testee = new Dequeuer(MailQueueName.fromString("test"), receiverProvider, mailLoader, serializer,
            new RecordingMetricFactory(), mailQueueView, MailQueueFactory.prefetchCount(10));
    }

    @Test
    void cancellationShouldDisposeMailsBufferedWaitingForAPreviousLoad() throws Exception {
        Mail mail2 = disposableMail();
        Mail mail3 = disposableMail();
        deliver(Mono.never(), loaded(mail2), loaded(mail3));
        when(mailQueueView.isPresent(any())).thenReturn(Mono.just(true));

        testee.deQueue().subscribe().dispose();

        verify((Disposable) mail2).dispose();
        verify((Disposable) mail3).dispose();
    }

    @Test
    void cancellationShouldDisposeMailsBeingFilteredOrWaitingToBeFiltered() throws Exception {
        Mail mail1 = disposableMail();
        Mail mail2 = disposableMail();
        deliver(loaded(mail1), loaded(mail2));
        when(mailQueueView.isPresent(any())).thenReturn(Mono.never());

        testee.deQueue().subscribe().dispose();

        verify((Disposable) mail1).dispose();
        verify((Disposable) mail2).dispose();
    }

    @Test
    void cancellationShouldNotDisposeEmittedMails() throws Exception {
        Mail mail1 = disposableMail();
        Mail mail2 = disposableMail();
        deliver(loaded(mail1), loaded(mail2));
        when(mailQueueView.isPresent(any())).thenReturn(Mono.just(true));

        List<? extends MailQueue.MailQueueItem> items = testee.deQueue().take(2).collectList().block();

        assertThat(items).extracting(MailQueue.MailQueueItem::getMail).containsExactly(mail1, mail2);
        verify((Disposable) mail1, never()).dispose();
        verify((Disposable) mail2, never()).dispose();
    }

    @Test
    void mailsLoadedAfterCancellationShouldBeDisposed() throws Exception {
        AtomicReference<Subscriber<? super MailWithEnqueueId>> lateLoad = new AtomicReference<>();
        // A load ignoring cancellation, completing after it
        deliver(Mono.fromDirect(subscriber -> {
            subscriber.onSubscribe(new Subscription() {
                @Override
                public void request(long n) {
                }

                @Override
                public void cancel() {
                }
            });
            lateLoad.set(subscriber);
        }));
        when(mailQueueView.isPresent(any())).thenReturn(Mono.just(true));

        testee.deQueue().subscribe().dispose();
        Mail mail = disposableMail();
        lateLoad.get().onNext(new MailWithEnqueueId(EnqueueId.generate(), mail, null));
        lateLoad.get().onComplete();

        verify((Disposable) mail).dispose();
    }

    @SafeVarargs
    private void deliver(Mono<MailWithEnqueueId>... loadResults) throws Exception {
        AcknowledgableDelivery[] deliveries = new AcknowledgableDelivery[loadResults.length];
        for (int i = 0; i < loadResults.length; i++) {
            byte[] body = String.valueOf(i).getBytes(StandardCharsets.UTF_8);
            MailReferenceDTO dto = mock(MailReferenceDTO.class);
            deliveries[i] = mock(AcknowledgableDelivery.class);
            when(deliveries[i].getBody()).thenReturn(body);
            when(serializer.read(body)).thenReturn(dto);
            when(mailLoader.load(dto)).thenReturn(loadResults[i]);
        }
        when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class)))
            .thenReturn(Flux.just(deliveries).concatWith(Flux.never()));
    }

    private Mono<MailWithEnqueueId> loaded(Mail mail) {
        return Mono.just(new MailWithEnqueueId(EnqueueId.generate(), mail, null));
    }

    private Mail disposableMail() {
        return mock(Mail.class, withSettings().extraInterfaces(Disposable.class));
    }
}
