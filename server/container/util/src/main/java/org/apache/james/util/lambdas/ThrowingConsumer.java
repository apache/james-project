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

import java.util.function.Consumer;

/**
 * A {@link Consumer} allowed to throw checked exceptions.
 *
 * Checked exceptions thrown when used as a plain {@link Consumer} are wrapped in a {@link ThrownByLambdaException}.
 */
@FunctionalInterface
public interface ThrowingConsumer<T> extends Consumer<T> {
    void doAccept(T t) throws Throwable;

    @Override
    default void accept(T t) {
        try {
            doAccept(t);
        } catch (Error | RuntimeException e) {
            throw e;
        } catch (Throwable e) {
            throw new ThrownByLambdaException(e);
        }
    }
}
