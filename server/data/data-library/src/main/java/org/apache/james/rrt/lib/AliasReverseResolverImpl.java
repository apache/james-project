/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 * http://www.apache.org/licenses/LICENSE-2.0                   *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ***************************************************************/

package org.apache.james.rrt.lib;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import jakarta.inject.Inject;
import jakarta.mail.internet.AddressException;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.core.Domain;
import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.rrt.api.AliasReverseResolver;
import org.apache.james.rrt.api.RecipientRewriteTable;
import org.apache.james.util.ReactorUtils;

import com.github.fge.lambdas.Throwing;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class AliasReverseResolverImpl implements AliasReverseResolver {
    private static final EnumSet<Mapping.Type> ALL_TYPES = EnumSet.allOf(Mapping.Type.class);
    private static final EnumSet<Mapping.Type> ALL_BUT_FORWARD = EnumSet.complementOf(EnumSet.of(Mapping.Type.Forward));

    private final RecipientRewriteTable recipientRewriteTable;

    @Inject
    public AliasReverseResolverImpl(RecipientRewriteTable recipientRewriteTable) {
        this.recipientRewriteTable = recipientRewriteTable;
    }

    @Override
    public Flux<MailAddress> listAddresses(Username user) {
        return Mono.fromCallable(() -> new DeliveryCheck(user.asMailAddress()))
            .flatMapMany(deliveryCheck -> candidateAddresses(user)
                .flatMapSequential(candidate -> Mono.just(candidate)
                    .filterWhen(deliveryCheck::reachesUser), ReactorUtils.DEFAULT_CONCURRENCY));
    }

    /**
     * Resolves the sole requested address, prior to looking for it in the candidates: the cost of refusing a sender does
     * not depend on the number of aliases of the user.
     */
    @Override
    public Mono<Boolean> hasAddress(Username user, MailAddress address) {
        return Mono.fromCallable(() -> new DeliveryCheck(user.asMailAddress()))
            .flatMap(deliveryCheck -> deliveryCheck.reachesUser(address))
            .flatMap(reachesUser -> {
                if (reachesUser) {
                    return candidateAddresses(user).any(address::equals);
                }
                return Mono.just(false);
            });
    }

    /**
     * Walks the aliases and the domain aliases backward, from the user.
     *
     * The mail of a candidate goes through the user, unless its resolution fails: this is up to {@link DeliveryCheck}.
     */
    private Flux<MailAddress> candidateAddresses(Username user) {
        Function<Domain, Flux<Domain>> domainAliases = memoizedDomainAliases();

        return relatedAliases(user)
            .flatMap(aliasWithDepth -> Flux.concat(
                Flux.just(aliasWithDepth.getLeft()),
                aliasDomainAddresses(aliasWithDepth.getLeft(), aliasWithDepth.getRight(), domainAliases)))
            .map(Throwing.function(Username::asMailAddress).sneakyThrow())
            .distinct();
    }

    private class DeliveryCheck {
        private final MailAddress userAddress;
        private final Mono<Set<MailAddress>> userRecipients;

        private DeliveryCheck(MailAddress userAddress) {
            this.userAddress = userAddress;
            this.userRecipients = resolve(userAddress, ALL_TYPES).cache();
        }

        /**
         * An address reaches the user when its mail is delivered to the user, or everywhere the mail of the user is
         * delivered (the user may forward its mail without keeping a copy).
         */
        private Mono<Boolean> reachesUser(MailAddress address) {
            if (address.equals(userAddress)) {
                return Mono.just(true);
            }
            return resolve(address, ALL_TYPES)
                .flatMap(recipients -> {
                    if (recipients.contains(userAddress)) {
                        return Mono.just(true);
                    }
                    return userRecipients.map(expected -> !expected.isEmpty() && recipients.containsAll(expected))
                        .defaultIfEmpty(false);
                })
                .switchIfEmpty(Mono.defer(() -> reachesUndeliverableUser(address)));
        }

        /**
         * Users manage their own forwards: a failing one should not revoke their addresses.
         */
        private Mono<Boolean> reachesUndeliverableUser(MailAddress address) {
            return userRecipients.hasElement()
                .flatMap(userIsDeliverable -> {
                    if (userIsDeliverable) {
                        return Mono.just(false);
                    }
                    return resolve(address, ALL_BUT_FORWARD)
                        .map(recipients -> recipients.contains(userAddress))
                        .defaultIfEmpty(false);
                });
        }
    }

    /**
     * Resolves the recipients of an address. Empty when its mail bounces: error mapping, mapping limit exceeded, or
     * rewrite into an invalid address.
     */
    private Mono<Set<MailAddress>> resolve(MailAddress address, EnumSet<Mapping.Type> mappingTypes) {
        return Mono.fromCallable(() -> recipientRewriteTable.getResolvedMappings(address.getLocalPart(), address.getDomain(), mappingTypes))
            .subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER)
            .map(mappings -> {
                if (mappings.isEmpty()) {
                    return Set.of(address);
                }
                return mappings.asStream()
                    .flatMap(mapping -> mapping.asMailAddress().stream())
                    .collect(Collectors.toSet());
            })
            .onErrorResume(AliasReverseResolverImpl::isResolutionFailure, e -> Mono.empty());
    }

    private static boolean isResolutionFailure(Throwable e) {
        return e instanceof RecipientRewriteTable.ErrorMappingException
            || e instanceof AddressException
            || e instanceof IllegalArgumentException;
    }

    /**
     * Delivery to an address that is {@code depth} rewrites away from the user also looks up the mappings of the
     * user itself, hence it needs at least {@code depth + 1} mapping loops.
     */
    private boolean isWithinMappingLimit(int depth) {
        return depth + 1 <= getMappingLimit();
    }

    /**
     * The address in an alias domain reaches the user unless it has user level mappings of its own, which take
     * precedence over the domain alias, and lead elsewhere.
     */
    private Mono<Boolean> resolvesTo(Username aliasDomainAddress, Username user) {
        return Mono.fromCallable(() -> recipientRewriteTable.getStoredMappings(MappingSource.fromUser(aliasDomainAddress)))
            .subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER)
            .map(mappings -> mappings.isEmpty() || mappings.asStream()
                .flatMap(mapping -> mapping.asMailAddress().stream())
                .anyMatch(address -> address.asString().equalsIgnoreCase(user.asString())));
    }

    private Flux<Pair<Username, Integer>> relatedAliases(Username user) {
        Pair<Username, Integer> userWithDepth = Pair.of(user, 0);
        return Flux.just(userWithDepth)
            .expand(value -> {
                if (!isWithinMappingLimit(value.getRight() + 1)) {
                    return Flux.empty();
                }
                return recipientRewriteTable.listSourcesReactive(Mapping.alias(value.getLeft().asString()))
                    .map(MappingSource::asUsername)
                    .handle(ReactorUtils.publishIfPresent())
                    .map(u -> Pair.of(u, value.getRight() + 1));
            });
    }

    /**
     * Expansion stops at an address that has user level mappings leading elsewhere: the mail of the addresses of its own
     * alias domains goes through it.
     */
    private Flux<Username> aliasDomainAddresses(Username user, int depth, Function<Domain, Flux<Domain>> domainAliases) {
        return user.getDomainPart()
            .map(domain -> {
                Set<Domain> visited = ConcurrentHashMap.newKeySet();
                visited.add(domain);
                return Flux.just(Pair.of(domain, depth))
                    .expand(value -> {
                        if (!isWithinMappingLimit(value.getRight() + 1)) {
                            return Flux.empty();
                        }
                        return domainAliases.apply(value.getLeft())
                            .filter(visited::add)
                            .filterWhen(aliasDomain -> resolvesTo(user.withOtherDomain(aliasDomain), user))
                            .map(aliasDomain -> Pair.of(aliasDomain, value.getRight() + 1));
                    })
                    .skip(1)
                    .map(value -> user.withOtherDomain(value.getLeft()));
            })
            .orElse(Flux.empty());
    }

    private Function<Domain, Flux<Domain>> memoizedDomainAliases() {
        Map<Domain, Flux<Domain>> memoized = new ConcurrentHashMap<>();
        return domain -> memoized.computeIfAbsent(domain, key -> recipientRewriteTable.listSourcesReactive(Mapping.domainAlias(key))
            .map(MappingSource::asDomain)
            .handle(ReactorUtils.<Domain>publishIfPresent())
            .cache());
    }

    private long getMappingLimit() {
        return recipientRewriteTable.getConfiguration().getMappingLimit();
    }
}
