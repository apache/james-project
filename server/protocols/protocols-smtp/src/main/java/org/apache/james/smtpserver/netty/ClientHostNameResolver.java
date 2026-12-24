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

import static org.apache.james.protocols.api.ProtocolSession.State.Connection;
import static org.apache.james.util.ReactorUtils.publishIfPresent;

import java.net.InetAddress;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;

import org.apache.commons.lang3.Strings;
import org.apache.james.dnsservice.api.DNSService;
import org.apache.james.protocols.smtp.SMTPSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Resolves the host name of the clients in the background: a slow reverse zone, which the client may well control, must
 * never hold the executor of the session, shared with other sessions.
 *
 * The outcome is to be read with {@link SMTPSession#getRemoteHostName()}.
 */
public class ClientHostNameResolver {
    private static final Logger LOGGER = LoggerFactory.getLogger(ClientHostNameResolver.class);

    // The name ends up in the headers of the message. At least a letter: an IP address is not a name.
    private static final Pattern VALID_HOST_NAME = Pattern.compile("[0-9._-]*[a-zA-Z][a-zA-Z0-9._-]*");
    private static final int MAX_HOST_NAME_LENGTH = 255;

    // Dedicated, so that slow resolutions do not hold the threads other components rely on. Shared by all the servers.
    private static final int MAX_CONCURRENT_RESOLUTIONS = 64;
    private static final int MAX_QUEUED_RESOLUTIONS_PER_THREAD = 16;
    private static final int IDLE_THREAD_TTL_IN_SECONDS = 60;
    private static final boolean DAEMON = true;
    private static final Scheduler REVERSE_DNS_SCHEDULER = Schedulers.newBoundedElastic(MAX_CONCURRENT_RESOLUTIONS,
        MAX_QUEUED_RESOLUTIONS_PER_THREAD, "smtp-reverse-dns", IDLE_THREAD_TTL_IN_SECONDS, DAEMON);

    private final DNSService dns;
    private final ReverseDnsConfiguration configuration;
    private final Scheduler scheduler;

    public ClientHostNameResolver(DNSService dns, ReverseDnsConfiguration configuration) {
        this(dns, configuration, REVERSE_DNS_SCHEDULER);
    }

    @VisibleForTesting
    ClientHostNameResolver(DNSService dns, ReverseDnsConfiguration configuration, Scheduler scheduler) {
        this.dns = dns;
        this.configuration = configuration;
        this.scheduler = scheduler;
    }

    public void resolveInBackground(SMTPSession session) {
        if (configuration.enabled()) {
            session.setAttachment(SMTPSession.REMOTE_HOST_NAME, resolve(session.getRemoteAddress().getAddress()).toFuture(), Connection);
        }
    }

    public void cancel(SMTPSession session) {
        session.getAttachment(SMTPSession.REMOTE_HOST_NAME, Connection)
            .ifPresent(hostName -> hostName.cancel(true));
    }

    private static boolean isValid(String hostName) {
        return hostName.length() <= MAX_HOST_NAME_LENGTH && VALID_HOST_NAME.matcher(hostName).matches();
    }

    private Mono<String> resolve(InetAddress address) {
        return Mono.fromCallable(() -> dns.getConfirmedHostName(address))
            .handle(publishIfPresent())
            .map(hostName -> Strings.CS.removeEnd(hostName, "."))
            .filter(ClientHostNameResolver::isValid)
            // Upon timeout, the thread doing the resolution is interrupted
            .subscribeOn(scheduler)
            .timeout(configuration.timeout(), Mono.fromRunnable(() -> LOGGER.info("Reverse DNS resolution of {} timed out", address.getHostAddress())))
            .onErrorResume(RejectedExecutionException.class, e -> {
                LOGGER.debug("Too many reverse DNS resolutions under way, skipping the one of {}", address.getHostAddress());
                return Mono.empty();
            })
            .onErrorResume(e -> {
                LOGGER.info("Reverse DNS resolution of {} failed", address.getHostAddress(), e);
                return Mono.empty();
            });
    }
}
