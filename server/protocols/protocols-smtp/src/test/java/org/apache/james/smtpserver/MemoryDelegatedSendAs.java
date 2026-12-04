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

package org.apache.james.smtpserver;

import java.util.HashSet;
import java.util.Set;

import org.apache.james.core.Username;
import org.apache.james.mailbox.DelegatedSendAs;

import reactor.core.publisher.Mono;

// The delegator / delegatee pairs restricted to sending on behalf
class MemoryDelegatedSendAs implements DelegatedSendAs {
    private final Set<String> restrictions = new HashSet<>();
    private boolean failing = false;

    void fail() {
        failing = true;
    }

    @Override
    public Mono<Boolean> canSendAs(Username delegator, Username delegatee) {
        if (failing) {
            return Mono.error(new RuntimeException("Simulated failure"));
        }
        return Mono.fromCallable(() -> !restrictions.contains(delegator.asString() + "/" + delegatee.asString()));
    }

    @Override
    public Mono<Void> setSendAs(Username delegator, Username delegatee, boolean sendAs) {
        return Mono.fromRunnable(() -> {
            if (sendAs) {
                restrictions.remove(delegator.asString() + "/" + delegatee.asString());
            } else {
                restrictions.add(delegator.asString() + "/" + delegatee.asString());
            }
        });
    }
}
