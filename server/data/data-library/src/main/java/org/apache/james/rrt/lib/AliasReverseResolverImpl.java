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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import jakarta.inject.Inject;
import jakarta.mail.internet.AddressException;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.core.Domain;
import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.rrt.api.AliasReverseResolver;
import org.apache.james.rrt.api.RecipientRewriteTable;
import org.apache.james.rrt.api.RecipientRewriteTableException;
import org.apache.james.util.ReactorUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class AliasReverseResolverImpl implements AliasReverseResolver {
    private static final Logger LOGGER = LoggerFactory.getLogger(AliasReverseResolverImpl.class);

    // Error mappings reject incoming mails, they say nothing about the addresses a user can send from.
    // Being a member of a group does not allow sending as the group: do not resolve its members, there can be thousands.
    private static final EnumSet<Mapping.Type> SENDER_TYPES = EnumSet.complementOf(EnumSet.of(Mapping.Type.Error, Mapping.Type.Group));
    private static final EnumSet<Mapping.Type> SENDER_TYPES_WITHOUT_FORWARD = EnumSet.complementOf(
        EnumSet.of(Mapping.Type.Error, Mapping.Type.Group, Mapping.Type.Forward));

    private final RecipientRewriteTable recipientRewriteTable;

    @Inject
    public AliasReverseResolverImpl(RecipientRewriteTable recipientRewriteTable) {
        this.recipientRewriteTable = recipientRewriteTable;
    }

    /**
     * Does not resolve the addresses, for the sake of performance: an address whose resolution exceeds the
     * mapping limit is listed, then refused by {@link #hasAddress}.
     */
    @Override
    public Flux<MailAddress> listAddresses(Username user) {
        return Flux.defer(() -> new SendersWalk(user, new LookupBudget(user)).addresses(alias -> true));
    }

    /**
     * Resolves the sole requested address, prior to looking for it among the addresses of the user: the cost of refusing
     * a sender does not depend on the number of aliases of the user.
     *
     * The sender is refused when this requires too many lookups.
     */
    @Override
    public Mono<Boolean> hasAddress(Username user, MailAddress address) {
        return Mono.defer(() -> {
            LookupBudget budget = new LookupBudget(user);

            return Mono.fromCallable(() -> new DeliveryCheck(user.asMailAddress(), budget))
                .flatMap(deliveryCheck -> deliveryCheck.reachesUser(address))
                .flatMap(reachesUser -> {
                    if (reachesUser) {
                        String localPart = Username.fromMailAddress(address).getLocalPart();
                        return new SendersWalk(user, budget)
                            .addresses(alias -> alias.getLocalPart().equals(localPart))
                            .any(address::equals);
                    }
                    return Mono.just(false);
                });
        });
    }

    /**
     * Bounds the number of lookups of a single operation, as mappings may be managed by the administrator of a domain, who
     * is not necessarily trusted.
     */
    private class LookupBudget {
        private final Username user;
        private final int maxLookups;
        private final AtomicInteger lookups;

        private LookupBudget(Username user) {
            this.user = user;
            this.maxLookups = recipientRewriteTable.getConfiguration().getSendersMaxLookups();
            this.lookups = new AtomicInteger();
        }

        private boolean tryLookup() {
            int lookup = lookups.incrementAndGet();
            if (lookup == maxLookups + 1) {
                LOGGER.warn("Finding the addresses {} can send from requires more than {} lookups: some addresses are not listed, or refused. " +
                    "See sendersMaxLookups in recipientrewritetable.xml", user.asString(), maxLookups);
            }
            return lookup <= maxLookups;
        }
    }

    /**
     * Resolves mappings the way the underlying table does, within the budget.
     */
    private class BoundedRecipientRewriteTable extends AbstractRecipientRewriteTable {
        private final LookupBudget budget;

        private BoundedRecipientRewriteTable(LookupBudget budget) {
            this.budget = budget;
            setConfiguration(recipientRewriteTable.getConfiguration());
        }

        @Override
        public Mappings getStoredMappings(MappingSource source) throws RecipientRewriteTableException {
            if (!budget.tryLookup()) {
                throw new LookupBudgetExceededException();
            }
            return recipientRewriteTable.getStoredMappings(source);
        }

        @Override
        public Map<MappingSource, Mappings> getAllMappings() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void addMapping(MappingSource source, Mapping mapping) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void removeMapping(MappingSource source, Mapping mapping) {
            throw new UnsupportedOperationException();
        }
    }

    private static class LookupBudgetExceededException extends RecipientRewriteTableException {
        private LookupBudgetExceededException() {
            super("Too many lookups");
        }
    }

    /**
     * Walks the aliases and the domain aliases backward, from the user. Addresses that would require lookups exceeding the
     * budget are left out.
     */
    private class SendersWalk {
        private final Username user;
        private final LookupBudget budget;
        private final Map<Domain, Flux<Domain>> domainAliases;

        private SendersWalk(Username user, LookupBudget budget) {
            this.user = user;
            this.budget = budget;
            this.domainAliases = new ConcurrentHashMap<>();
        }

        /**
         * @param inAliasDomains the aliases whose addresses in the alias domains are looked for
         */
        private Flux<MailAddress> addresses(Predicate<Username> inAliasDomains) {
            return relatedAliases()
                .flatMap(aliasWithDepth -> {
                    Username alias = aliasWithDepth.getLeft();
                    if (inAliasDomains.test(alias)) {
                        return Flux.concat(Flux.just(alias), aliasDomainAddresses(alias, aliasWithDepth.getRight()));
                    }
                    return Flux.just(alias);
                })
                .map(Throwing.function(Username::asMailAddress).sneakyThrow())
                .distinct();
        }

        private Flux<Pair<Username, Integer>> relatedAliases() {
            Set<Username> visited = ConcurrentHashMap.newKeySet();
            visited.add(user);
            return Flux.just(Pair.of(user, 0))
                .expand(value -> {
                    if (!isWithinMappingLimit(value.getRight() + 1) || !budget.tryLookup()) {
                        return Flux.empty();
                    }
                    return recipientRewriteTable.listSourcesReactive(Mapping.alias(value.getLeft().asString()))
                        .map(MappingSource::asUsername)
                        .handle(ReactorUtils.<Username>publishIfPresent())
                        .filter(visited::add)
                        .map(alias -> Pair.of(alias, value.getRight() + 1));
                });
        }

        /**
         * Expansion stops at an address that has user level mappings leading elsewhere: the mail of the addresses of its
         * own alias domains goes through it.
         */
        private Flux<Username> aliasDomainAddresses(Username alias, int depth) {
            return alias.getDomainPart()
                .map(domain -> {
                    Set<Domain> visited = ConcurrentHashMap.newKeySet();
                    visited.add(domain);
                    return Flux.just(Pair.of(domain, depth))
                        .expand(value -> {
                            if (!isWithinMappingLimit(value.getRight() + 1)) {
                                return Flux.empty();
                            }
                            return domainAliases(value.getLeft())
                                .filter(visited::add)
                                .filterWhen(aliasDomain -> resolvesTo(alias.withOtherDomain(aliasDomain), alias))
                                .map(aliasDomain -> Pair.of(aliasDomain, value.getRight() + 1));
                        })
                        .skip(1)
                        .map(value -> alias.withOtherDomain(value.getLeft()));
                })
                .orElse(Flux.empty());
        }

        private Flux<Domain> domainAliases(Domain domain) {
            return domainAliases.computeIfAbsent(domain, key -> Flux.defer(() -> {
                    if (!budget.tryLookup()) {
                        return Flux.<MappingSource>empty();
                    }
                    return recipientRewriteTable.listSourcesReactive(Mapping.domainAlias(key));
                })
                .map(MappingSource::asDomain)
                .handle(ReactorUtils.<Domain>publishIfPresent())
                .cache());
        }

        /**
         * The address in an alias domain reaches the user unless it has user level mappings of its own, which take
         * precedence over the domain alias, and lead elsewhere.
         */
        private Mono<Boolean> resolvesTo(Username aliasDomainAddress, Username alias) {
            if (!budget.tryLookup()) {
                return Mono.just(false);
            }
            return Mono.fromCallable(() -> recipientRewriteTable.getStoredMappings(MappingSource.fromUser(aliasDomainAddress)))
                .subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER)
                .map(mappings -> mappings.isEmpty() || mappings.asStream()
                    .filter(mapping -> SENDER_TYPES.contains(mapping.getType()))
                    .flatMap(mapping -> mapping.asMailAddress().stream())
                    .anyMatch(address -> address.asString().equalsIgnoreCase(alias.asString())));
        }

        /**
         * Delivery to an address that is {@code depth} rewrites away from the user also looks up the mappings of the
         * user itself, hence it needs at least {@code depth + 1} mapping loops.
         */
        private boolean isWithinMappingLimit(int depth) {
            return depth + 1 <= recipientRewriteTable.getConfiguration().getMappingLimit();
        }
    }

    private class DeliveryCheck {
        private final MailAddress userAddress;
        private final RecipientRewriteTable boundedRecipientRewriteTable;
        private final Mono<Set<MailAddress>> userRecipients;

        private DeliveryCheck(MailAddress userAddress, LookupBudget budget) {
            this.userAddress = userAddress;
            this.boundedRecipientRewriteTable = new BoundedRecipientRewriteTable(budget);
            this.userRecipients = resolve(userAddress, SENDER_TYPES).cache();
        }

        /**
         * An address reaches the user when its mail is delivered to the user, or everywhere the mail of the user is
         * delivered (the user may forward its mail without keeping a copy).
         */
        private Mono<Boolean> reachesUser(MailAddress address) {
            if (address.equals(userAddress)) {
                return Mono.just(true);
            }
            return resolve(address, SENDER_TYPES)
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
                    return resolve(address, SENDER_TYPES_WITHOUT_FORWARD)
                        .map(recipients -> recipients.contains(userAddress))
                        .defaultIfEmpty(false);
                });
        }

        /**
         * Resolves the recipients of an address. Empty when the resolution fails: mapping limit or lookup budget
         * exceeded, or rewrite into an invalid address.
         */
        private Mono<Set<MailAddress>> resolve(MailAddress address, EnumSet<Mapping.Type> mappingTypes) {
            return Mono.fromCallable(() -> boundedRecipientRewriteTable.getResolvedMappings(address.getLocalPart(), address.getDomain(), mappingTypes))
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
    }

    private static boolean isResolutionFailure(Throwable e) {
        return e instanceof RecipientRewriteTable.ErrorMappingException
            || e instanceof LookupBudgetExceededException
            || e instanceof AddressException
            || e instanceof IllegalArgumentException;
    }
}
