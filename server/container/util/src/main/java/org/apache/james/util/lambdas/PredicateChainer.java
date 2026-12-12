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

import java.util.function.Predicate;

public class PredicateChainer<T> implements ThrowingPredicate<T> {
    private final ThrowingPredicate<T> throwing;

    public PredicateChainer(ThrowingPredicate<T> throwing) {
        this.throwing = throwing;
    }

    @Override
    public boolean doTest(T t) throws Throwable {
        return throwing.doTest(t);
    }

    /**
     * Rethrows checked exceptions as is, without declaring them.
     */
    public Predicate<T> sneakyThrow() {
        return t -> {
            try {
                return throwing.doTest(t);
            } catch (Throwable e) {
                throw Sneaky.rethrow(e);
            }
        };
    }

    /**
     * Returns the given value upon checked exceptions. Unchecked exceptions are propagated.
     */
    public Predicate<T> orReturn(boolean defaultValue) {
        return t -> {
            try {
                return throwing.doTest(t);
            } catch (Error | RuntimeException e) {
                throw e;
            } catch (Throwable e) {
                return defaultValue;
            }
        };
    }
}
