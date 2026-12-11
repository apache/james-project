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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
        return Mono.fromCallable(user::asMailAddress)
            .flatMapMany(userAddress -> {
                Mono<Set<MailAddress>> userRecipients = resolve(userAddress, ALL_BUT_FORWARD).cache();
                Mono<Boolean> userIsDeliverable = resolve(userAddress, ALL_TYPES).hasElement().cache();

                return candidateAddresses(user)
                    .flatMapSequential(candidate -> Mono.just(candidate)
                        .filter(userAddress::equals)
                        .switchIfEmpty(Mono.just(candidate)
                            .filterWhen(address -> reachesUser(address, userAddress, userRecipients))
                            .filterWhen(address -> isDeliverable(address, userIsDeliverable))),
                        ReactorUtils.DEFAULT_CONCURRENCY);
            });
    }

    /**
     * Walks the aliases and the domain aliases backward, from the user. This only looks at one mapping at a time: whether
     * the mail of a candidate actually reaches the user is up to {@link #reachesUser}.
     */
    private Flux<MailAddress> candidateAddresses(Username user) {
        CanSendFromImpl.DomainFetcher domains = domainFetcher();

        return relatedAliases(user)
            .flatMap(aliasWithDepth -> {
                Username allowedUser = aliasWithDepth.getLeft();
                return allowedUser.getDomainPart()
                    .map(domain -> Flux.concat(
                        Flux.just(allowedUser),
                        domains.fetch(domain)
                            .filter(domainWithDepth -> isWithinMappingLimit(aliasWithDepth.getRight() + domainWithDepth.getRight()))
                            .map(domainWithDepth -> allowedUser.withOtherDomain(domainWithDepth.getLeft()))
                            .filterWhen(aliasDomainAddress -> resolvesTo(aliasDomainAddress, allowedUser))))
                    .orElseGet(() -> Flux.just(allowedUser));
            })
            .map(Throwing.function(Username::asMailAddress).sneakyThrow())
            .distinct();
    }

    /**
     * An address reaches the user when its mail is delivered to the user, or everywhere the mail of the user is delivered
     * (an administrator may have redirected the user).
     *
     * Forwards are left out, as they are applied once the recipient is resolved: users manage their own forwards, which
     * should neither grant nor revoke an address.
     */
    private Mono<Boolean> reachesUser(MailAddress address, MailAddress userAddress, Mono<Set<MailAddress>> userRecipients) {
        return resolve(address, ALL_BUT_FORWARD)
            .flatMap(recipients -> {
                if (recipients.contains(userAddress)) {
                    return Mono.just(true);
                }
                return userRecipients.map(expected -> !expected.isEmpty() && recipients.containsAll(expected));
            })
            .defaultIfEmpty(false);
    }

    /**
     * Forwards count in the mapping limit when the mailet container is configured to resolve them along with the other
     * mappings: the mail of the address should not bounce when the one of the user does not.
     */
    private Mono<Boolean> isDeliverable(MailAddress address, Mono<Boolean> userIsDeliverable) {
        return resolve(address, ALL_TYPES)
            .hasElement()
            .flatMap(deliverable -> {
                if (deliverable) {
                    return Mono.just(true);
                }
                return userIsDeliverable.map(userDeliverable -> !userDeliverable);
            });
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

    private CanSendFromImpl.DomainFetcher domainFetcher() {
        return new CanSendFromImpl.DomainFetcher() {
            private final Map<Domain, List<Pair<Domain, Integer>>> memoized = new ConcurrentHashMap<>();
            @Override
            public Flux<Pair<Domain, Integer>> fetch(Domain domain) {
                if (memoized.containsKey(domain)) {
                    return Flux.fromIterable(memoized.get(domain));
                }
                return fetchDomains(domain)
                    .collect(Collectors.toList())
                    .doOnNext(next -> memoized.put(domain, next))
                    .flatMapIterable(i -> i);
            }
        };
    }

    private Flux<Pair<Domain, Integer>> fetchDomains(Domain domain) {
        Pair<Domain, Integer> domainWithDepth = Pair.of(domain, 0);
        Flux<Pair<Domain, Integer>> flux = Flux.just(domainWithDepth);
        return expandDomains(flux, domain);
    }

    private Flux<Pair<Domain, Integer>> expandDomains(Flux<Pair<Domain, Integer>> flux, Domain domain) {
        Set<Domain> visited = ConcurrentHashMap.newKeySet();
        visited.add(domain);
        return flux.expand(value -> {
                if (!isWithinMappingLimit(value.getRight() + 1)) {
                    return Flux.empty();
                }
                return recipientRewriteTable.listSourcesReactive(Mapping.domainAlias(value.getKey()))
                    .map(MappingSource::asDomain)
                    .handle(ReactorUtils.publishIfPresent())
                    .filter(visited::add)
                    .map(u -> Pair.of(u, value.getRight() + 1));
            });
    }

    private long getMappingLimit() {
        return recipientRewriteTable.getConfiguration().getMappingLimit();
    }
}
