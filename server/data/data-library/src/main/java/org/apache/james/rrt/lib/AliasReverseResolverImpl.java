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

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import jakarta.inject.Inject;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.core.Domain;
import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.rrt.api.AliasReverseResolver;
import org.apache.james.rrt.api.RecipientRewriteTable;
import org.apache.james.util.ReactorUtils;
import org.apache.james.util.lambdas.Throwing;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class AliasReverseResolverImpl implements AliasReverseResolver {
    private final RecipientRewriteTable recipientRewriteTable;

    @Inject
    public AliasReverseResolverImpl(RecipientRewriteTable recipientRewriteTable) {
        this.recipientRewriteTable = recipientRewriteTable;
    }

    @Override
    public Flux<MailAddress> listAddresses(Username user) {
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
     * Delivery to an address that is {@code depth} rewrites away from the user also looks up the mappings of the
     * user itself, hence it needs {@code depth + 1} mapping loops.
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
