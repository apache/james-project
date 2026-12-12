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

import java.util.function.Supplier;

public class SupplierChainer<T> implements ThrowingSupplier<T> {
    private final ThrowingSupplier<T> throwing;

    public SupplierChainer(ThrowingSupplier<T> throwing) {
        this.throwing = throwing;
    }

    @Override
    public T doGet() throws Throwable {
        return throwing.doGet();
    }

    /**
     * Rethrows checked exceptions as is, without declaring them.
     */
    public Supplier<T> sneakyThrow() {
        return () -> {
            try {
                return throwing.doGet();
            } catch (Throwable e) {
                throw Sneaky.rethrow(e);
            }
        };
    }

    /**
     * Returns the given value upon checked exceptions. Unchecked exceptions are propagated.
     */
    public Supplier<T> orReturn(T defaultValue) {
        return () -> {
            try {
                return throwing.doGet();
            } catch (Error | RuntimeException e) {
                throw e;
            } catch (Throwable e) {
                return defaultValue;
            }
        };
    }
}
