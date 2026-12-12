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

import java.util.function.BiConsumer;

public class BiConsumerChainer<T, U> implements ThrowingBiConsumer<T, U> {
    private final ThrowingBiConsumer<T, U> throwing;

    public BiConsumerChainer(ThrowingBiConsumer<T, U> throwing) {
        this.throwing = throwing;
    }

    @Override
    public void doAccept(T t, U u) throws Throwable {
        throwing.doAccept(t, u);
    }

    /**
     * Rethrows checked exceptions as is, without declaring them.
     */
    public BiConsumer<T, U> sneakyThrow() {
        return (t, u) -> {
            try {
                throwing.doAccept(t, u);
            } catch (Throwable e) {
                throw Sneaky.rethrow(e);
            }
        };
    }

    /**
     * Ignores checked exceptions. Unchecked exceptions are propagated.
     */
    public BiConsumer<T, U> orDoNothing() {
        return (t, u) -> {
            try {
                throwing.doAccept(t, u);
            } catch (Error | RuntimeException e) {
                throw e;
            } catch (Throwable e) {
                // ignored
            }
        };
    }
}
