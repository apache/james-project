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

package org.apache.james.smtpserver.netty;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.util.DurationParser;

/**
 * @param enabled whether to resolve the host name of the clients
 * @param timeout time after which the host name of a client is given up. It only applies to this resolution, not to the
 *                other usages of the DNS.
 */
public record ReverseDnsConfiguration(boolean enabled, Duration timeout) {
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(2);
    public static final ReverseDnsConfiguration DEFAULT = new ReverseDnsConfiguration(true, DEFAULT_TIMEOUT);

    public static ReverseDnsConfiguration parse(HierarchicalConfiguration<ImmutableNode> configuration) throws ConfigurationException {
        return new ReverseDnsConfiguration(
            configuration.getBoolean("reverseDns.enabled", true),
            parseTimeout(configuration));
    }

    private static Duration parseTimeout(HierarchicalConfiguration<ImmutableNode> configuration) throws ConfigurationException {
        try {
            Duration timeout = Optional.ofNullable(configuration.getString("reverseDns.timeout", null))
                .map(value -> DurationParser.parse(value, ChronoUnit.SECONDS))
                .orElse(DEFAULT_TIMEOUT);
            if (timeout.isZero()) {
                throw new ConfigurationException("'reverseDns.timeout' must be strictly positive. Set 'reverseDns.enabled' to false to disable reverse DNS resolution");
            }
            return timeout;
        } catch (IllegalArgumentException e) {
            throw new ConfigurationException("Invalid value for 'reverseDns.timeout'", e);
        }
    }
}
