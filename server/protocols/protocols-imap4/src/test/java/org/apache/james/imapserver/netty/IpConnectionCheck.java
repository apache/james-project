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

package org.apache.james.imapserver.netty;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Set;

import org.apache.james.imap.api.ConnectionCheck;
import org.reactivestreams.Publisher;

import com.google.common.annotations.VisibleForTesting;

import reactor.core.publisher.Mono;

public class IpConnectionCheck implements ConnectionCheck {
    private Set<String> bannedIps = Set.of();
    private Duration delay = Duration.ZERO;
    private RuntimeException error = new ConnectionRejectedException("Banned");

    @Override
    @VisibleForTesting
    public Publisher<Void> validate(InetSocketAddress remoteAddress) {
        String ip = remoteAddress.getAddress().getHostAddress();
        // check against bannedIps
        if (bannedIps.contains(ip)) {
            return Mono.<Void>error(error)
                .delaySubscription(delay);
        } else {
            return Mono.empty();
        }
    }

    public void setBannedIps(Set<String> bannedIps) {
        this.bannedIps = bannedIps;
    }

    public void setError(RuntimeException error) {
        this.error = error;
    }

    public void setDelay(Duration delay) {
        this.delay = delay;
    }
}
