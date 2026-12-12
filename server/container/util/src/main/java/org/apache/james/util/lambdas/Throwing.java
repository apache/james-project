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

/**
 * Adapts lambdas throwing checked exceptions to the standard functional interfaces.
 *
 * <pre>
 * stream.map(Throwing.function(Files::readString).sneakyThrow())
 * </pre>
 *
 * Originally inspired by com.github.fge:throwing-lambdas.
 */
public final class Throwing {
    public static <T> ConsumerChainer<T> consumer(ThrowingConsumer<T> throwing) {
        return new ConsumerChainer<>(throwing);
    }

    public static <T, U> BiConsumerChainer<T, U> biConsumer(ThrowingBiConsumer<T, U> throwing) {
        return new BiConsumerChainer<>(throwing);
    }

    public static IntConsumerChainer intConsumer(ThrowingIntConsumer throwing) {
        return new IntConsumerChainer(throwing);
    }

    public static LongConsumerChainer longConsumer(ThrowingLongConsumer throwing) {
        return new LongConsumerChainer(throwing);
    }

    public static RunnableChainer runnable(ThrowingRunnable throwing) {
        return new RunnableChainer(throwing);
    }

    public static <T, R> FunctionChainer<T, R> function(ThrowingFunction<T, R> throwing) {
        return new FunctionChainer<>(throwing);
    }

    public static <T, U, R> BiFunctionChainer<T, U, R> biFunction(ThrowingBiFunction<T, U, R> throwing) {
        return new BiFunctionChainer<>(throwing);
    }

    public static <R> IntFunctionChainer<R> intFunction(ThrowingIntFunction<R> throwing) {
        return new IntFunctionChainer<>(throwing);
    }

    public static <T> BinaryOperatorChainer<T> binaryOperator(ThrowingBinaryOperator<T> throwing) {
        return new BinaryOperatorChainer<>(throwing);
    }

    public static <T> SupplierChainer<T> supplier(ThrowingSupplier<T> throwing) {
        return new SupplierChainer<>(throwing);
    }

    public static <T> PredicateChainer<T> predicate(ThrowingPredicate<T> throwing) {
        return new PredicateChainer<>(throwing);
    }

    private Throwing() {
    }
}
