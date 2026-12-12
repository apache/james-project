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

package org.apache.james.util.lambdas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

class ThrowingTest {
    private static String failChecked(String value) throws IOException {
        throw new IOException("checked " + value);
    }

    private static String failUnchecked(String value) {
        throw new IllegalStateException("unchecked " + value);
    }

    @Test
    void sneakyThrowShouldRethrowCheckedExceptionsAsIs() {
        assertThatThrownBy(() -> Optional.of("a").map(Throwing.function(ThrowingTest::failChecked).sneakyThrow()))
            .isInstanceOf(IOException.class)
            .hasMessage("checked a");
    }

    @Test
    void sneakyThrowShouldReturnTheResult() {
        assertThat(Optional.of("a").map(Throwing.function((String value) -> value.toUpperCase(Locale.US)).sneakyThrow()))
            .contains("A");
    }

    @Test
    void plainUsageShouldWrapCheckedExceptions() {
        assertThatThrownBy(() -> Optional.of("a").map(Throwing.function(ThrowingTest::failChecked)))
            .isInstanceOf(ThrownByLambdaException.class)
            .cause()
            .isInstanceOf(IOException.class);
    }

    @Test
    void plainUsageShouldPropagateUncheckedExceptions() {
        assertThatThrownBy(() -> Optional.of("a").map(Throwing.function(ThrowingTest::failUnchecked)))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void orReturnShouldReturnTheDefaultValueUponCheckedExceptions() {
        assertThat(Optional.of("a").map(Throwing.function(ThrowingTest::failChecked).orReturn("default")))
            .contains("default");
    }

    @Test
    void orReturnShouldPropagateUncheckedExceptions() {
        assertThatThrownBy(() -> Optional.of("a").map(Throwing.function(ThrowingTest::failUnchecked).orReturn("default")))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void orDoNothingShouldIgnoreCheckedExceptions() {
        Consumer<String> consumer = Throwing.consumer(ThrowingTest::failChecked).orDoNothing();

        assertThatCode(() -> consumer.accept("a")).doesNotThrowAnyException();
    }

    @Test
    void orDoNothingShouldPropagateUncheckedExceptions() {
        Runnable runnable = Throwing.runnable(() -> failUnchecked("a")).orDoNothing();

        assertThatThrownBy(runnable::run).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void runnableShouldRun() {
        AtomicInteger counter = new AtomicInteger();

        Throwing.runnable(counter::incrementAndGet).sneakyThrow().run();

        assertThat(counter.get()).isEqualTo(1);
    }
}
