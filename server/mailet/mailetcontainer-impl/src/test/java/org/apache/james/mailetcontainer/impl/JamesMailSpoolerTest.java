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

package org.apache.james.mailetcontainer.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.james.lifecycle.api.Disposable;
import org.apache.james.mailetcontainer.api.MailProcessor;
import org.apache.james.mailrepository.api.MailRepositoryStore;
import org.apache.james.mailrepository.api.MailRepositoryUrl;
import org.apache.james.metrics.api.NoopGaugeRegistry;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.queue.api.MailQueue;
import org.apache.james.queue.api.MailQueueFactory;
import org.apache.mailet.Mail;
import org.apache.mailet.PerRecipientHeaders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.common.util.concurrent.Uninterruptibles;

import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

class JamesMailSpoolerTest {
    @BeforeEach
    void setUp() {
        // Subscribe the spool consumers on the calling thread so that the live consumers can be counted synchronously
        Schedulers.setFactory(new Schedulers.Factory() {
            @Override
            public Scheduler newBoundedElastic(int threadCap, int queuedTaskCap, ThreadFactory threadFactory, int ttlSeconds) {
                return Schedulers.immediate();
            }
        });
    }

    @AfterEach
    void tearDown() {
        Schedulers.resetFactory();
    }

    @Test
    void disposeShouldStopEveryConsumerWhenRestartsAreConcurrent() throws Exception {
        AtomicInteger dequeueCalls = new AtomicInteger();
        AtomicInteger liveConsumers = new AtomicInteger();
        CountDownLatch firstRestartCanProceed = new CountDownLatch(1);

        MailQueue queue = mock(MailQueue.class);
        when(queue.deQueue()).thenAnswer(invocation -> {
            if (dequeueCalls.incrementAndGet() == 2) {
                // The first restart is building its consumer
                firstRestartCanProceed.await();
            }
            return Flux.<MailQueue.MailQueueItem>never()
                .doOnSubscribe(any -> liveConsumers.incrementAndGet())
                .doOnCancel(liveConsumers::decrementAndGet);
        });
        MailQueueFactory<MailQueue> queueFactory = mock(MailQueueFactory.class);
        when(queueFactory.createQueue(any(), any())).thenReturn(queue);

        JamesMailSpooler spooler = new JamesMailSpooler(new RecordingMetricFactory(), new NoopGaugeRegistry(),
            mail -> { }, mock(MailRepositoryStore.class), queueFactory);
        spooler.configure(new JamesMailSpooler.Configuration(1, MailRepositoryUrl.from("memory://var/mail/error")));
        spooler.init();

        Thread firstRestart = new Thread(spooler::restart);
        firstRestart.start();
        await().until(() -> dequeueCalls.get() == 2);

        Thread secondRestart = new Thread(spooler::restart);
        secondRestart.start();
        await().until(() -> secondRestart.getState() == Thread.State.BLOCKED
            || secondRestart.getState() == Thread.State.TERMINATED);

        firstRestartCanProceed.countDown();
        firstRestart.join();
        secondRestart.join();

        spooler.dispose();

        assertThat(liveConsumers.get()).isZero();
    }

    @Test
    void disposeShouldReleaseMailsWhoseProcessingNeverStarted() throws Exception {
        // The processing scheduler never runs its tasks
        useProcessingScheduler(Schedulers.fromExecutor(task -> { }));
        Mail mail = disposableMail();
        MailQueue.MailQueueItem item = queueItem(mail);
        MailProcessor mailProcessor = mock(MailProcessor.class);
        JamesMailSpooler spooler = spooler(mailProcessor, item);

        spooler.dispose();

        verify(mailProcessor, never()).service(any());
        verify(item, never()).done(any());
        verify((Disposable) mail).dispose();
    }

    @Test
    void mailsRejectedByTheProcessingSchedulerShouldBeRequeuedAndReleased() throws Exception {
        useProcessingScheduler(Schedulers.fromExecutor(task -> {
            throw new RejectedExecutionException("shutting down");
        }));
        Mail mail = disposableMail();
        MailQueue.MailQueueItem item = queueItem(mail);
        MailProcessor mailProcessor = mock(MailProcessor.class);
        JamesMailSpooler spooler = spooler(mailProcessor, item);

        spooler.dispose();

        verify(mailProcessor, never()).service(any());
        verify(item).done(MailQueue.MailQueueItem.CompletionStatus.RETRY);
        verify((Disposable) mail).dispose();
    }

    @Test
    void processedMailsShouldBeReleasedOnce() throws Exception {
        Mail mail = disposableMail();
        MailProcessor mailProcessor = mock(MailProcessor.class);
        JamesMailSpooler spooler = spooler(mailProcessor, queueItem(mail));

        await().untilAsserted(() -> verify(mailProcessor).service(mail));
        spooler.dispose();

        verify((Disposable) mail, times(1)).dispose();
    }

    @Test
    void cancellationShouldNotReleaseAMailBeforeItsProcessingIsOver() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            useProcessingScheduler(Schedulers.fromExecutor(executor::execute));
            CountDownLatch processingStarted = new CountDownLatch(1);
            CountDownLatch processingCanEnd = new CountDownLatch(1);
            Mail mail = disposableMail();
            JamesMailSpooler spooler = spooler(processedMail -> {
                processingStarted.countDown();
                Uninterruptibles.awaitUninterruptibly(processingCanEnd);
            }, queueItem(mail));
            assertThat(processingStarted.await(10, TimeUnit.SECONDS)).isTrue();

            spooler.dispose();

            verify((Disposable) mail, never()).dispose();
            processingCanEnd.countDown();
            await().untilAsserted(() -> verify((Disposable) mail, times(1)).dispose());
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Uses the given scheduler for the mail processing, identified by its thread names ("spooler"), the queue
     * consumption keeps subscribing on the calling thread.
     */
    private void useProcessingScheduler(Scheduler processingScheduler) {
        Schedulers.setFactory(new Schedulers.Factory() {
            @Override
            public Scheduler newBoundedElastic(int threadCap, int queuedTaskCap, ThreadFactory threadFactory, int ttlSeconds) {
                if (threadFactory.newThread(() -> { }).getName().startsWith("spooler-")) {
                    return processingScheduler;
                }
                return Schedulers.immediate();
            }
        });
    }

    private Mail disposableMail() {
        Mail mail = mock(Mail.class, withSettings().extraInterfaces(Disposable.class));
        when(mail.getPerRecipientSpecificHeaders()).thenReturn(new PerRecipientHeaders());
        return mail;
    }

    private MailQueue.MailQueueItem queueItem(Mail mail) {
        MailQueue.MailQueueItem item = mock(MailQueue.MailQueueItem.class);
        when(item.getMail()).thenReturn(mail);
        return item;
    }

    private JamesMailSpooler spooler(MailProcessor mailProcessor, MailQueue.MailQueueItem item) {
        MailQueue queue = mock(MailQueue.class);
        when(queue.deQueue()).thenReturn(Flux.just(item).concatWith(Flux.never()));
        MailQueueFactory<MailQueue> queueFactory = mock(MailQueueFactory.class);
        when(queueFactory.createQueue(any(), any())).thenReturn(queue);

        JamesMailSpooler spooler = new JamesMailSpooler(new RecordingMetricFactory(), new NoopGaugeRegistry(),
            mailProcessor, mock(MailRepositoryStore.class), queueFactory);
        spooler.configure(new JamesMailSpooler.Configuration(1, MailRepositoryUrl.from("memory://var/mail/error")));
        spooler.init();
        return spooler;
    }

    @Test
    void isRunningShouldBeFalseBeforeInit() {
        JamesMailSpooler spooler = spooler(mock(MailQueueFactory.class));
        spooler.configure(configuration(1));

        assertThat(spooler.isRunning()).isFalse();
    }

    @Test
    void isRunningShouldBeTrueAfterInit() {
        JamesMailSpooler spooler = spooler(neverDequeuingQueueFactory());
        spooler.configure(configuration(1));
        spooler.init();

        assertThat(spooler.isRunning()).isTrue();
    }

    @Test
    void isRunningShouldBeFalseWhenDeactivated() {
        JamesMailSpooler spooler = spooler(neverDequeuingQueueFactory());
        spooler.configure(configuration(0));
        spooler.init();

        assertThat(spooler.isRunning()).isFalse();
    }

    @Test
    void restartShouldNotStartTheSpoolerBeforeConfiguration() {
        MailQueueFactory<MailQueue> queueFactory = neverDequeuingQueueFactory();
        JamesMailSpooler spooler = spooler(queueFactory);

        spooler.restart();

        assertThat(spooler.isRunning()).isFalse();
        verifyNoInteractions(queueFactory);
    }

    @Test
    void restartShouldNotStartTheSpoolerBeforeInit() {
        MailQueueFactory<MailQueue> queueFactory = neverDequeuingQueueFactory();
        JamesMailSpooler spooler = spooler(queueFactory);
        spooler.configure(configuration(1));

        spooler.restart();

        assertThat(spooler.isRunning()).isFalse();
        verifyNoInteractions(queueFactory);
    }

    @Test
    void restartShouldNotStartTheSpoolerAfterDispose() {
        JamesMailSpooler spooler = spooler(neverDequeuingQueueFactory());
        spooler.configure(configuration(1));
        spooler.init();
        spooler.dispose();

        spooler.restart();

        assertThat(spooler.isRunning()).isFalse();
    }

    private JamesMailSpooler spooler(MailQueueFactory<?> queueFactory) {
        return new JamesMailSpooler(new RecordingMetricFactory(), new NoopGaugeRegistry(),
            mail -> { }, mock(MailRepositoryStore.class), queueFactory);
    }

    private JamesMailSpooler.Configuration configuration(int threads) {
        return new JamesMailSpooler.Configuration(threads, MailRepositoryUrl.from("memory://var/mail/error"));
    }

    private MailQueueFactory<MailQueue> neverDequeuingQueueFactory() {
        MailQueue queue = mock(MailQueue.class);
        when(queue.deQueue()).thenReturn(Flux.never());
        MailQueueFactory<MailQueue> queueFactory = mock(MailQueueFactory.class);
        when(queueFactory.createQueue(any(), any())).thenReturn(queue);
        return queueFactory;
    }
}
