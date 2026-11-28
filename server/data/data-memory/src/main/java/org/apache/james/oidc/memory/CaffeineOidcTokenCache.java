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

package org.apache.james.oidc.memory;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;

import jakarta.inject.Inject;

import org.apache.james.core.Username;
import org.apache.james.oidc.LoggedOutSessionException;
import org.apache.james.oidc.OidcTokenCache;
import org.apache.james.oidc.OidcTokenCacheConfiguration;
import org.apache.james.oidc.Sid;
import org.apache.james.oidc.Token;
import org.apache.james.oidc.TokenInfo;
import org.apache.james.oidc.TokenInfoResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.benmanes.caffeine.cache.AsyncCacheLoader;
import com.github.benmanes.caffeine.cache.AsyncLoadingCache;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.github.benmanes.caffeine.cache.Ticker;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.HashMultimap;
import com.google.common.collect.Multimaps;
import com.google.common.collect.SetMultimap;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

public class CaffeineOidcTokenCache implements OidcTokenCache {

    private static final Logger LOGGER = LoggerFactory.getLogger(CaffeineOidcTokenCache.class);
    private static final long DEFAULT_TOKEN_CACHE_MAX_SIZE = 10_000;

    private final AsyncLoadingCache<Token, TokenInfo> cacheToken;
    private final SetMultimap<Sid, Token> sidToTokens = Multimaps.synchronizedSetMultimap(HashMultimap.create());
    // Sessions logged out within the cache expiration. invalidate(sid) evicts the tokens indexed at that time; a token
    // indexed later (its validation was in flight, or the removal listener unindexed a reloaded token) is caught here.
    private final Cache<Sid, Boolean> loggedOutSids;

    @Inject
    public CaffeineOidcTokenCache(TokenInfoResolver tokenInfoResolver, OidcTokenCacheConfiguration configuration) {
        this(tokenInfoResolver, configuration, Ticker.systemTicker(), ForkJoinPool.commonPool());
    }

    @VisibleForTesting
    CaffeineOidcTokenCache(TokenInfoResolver tokenInfoResolver, OidcTokenCacheConfiguration configuration, Ticker ticker, Executor executor) {
        AsyncCacheLoader<Token, TokenInfo> cacheLoader = (token, loadExecutor) -> tokenInfoResolver.apply(token)
            .map(tokenInfo -> {
                tokenInfo.sid().ifPresentOrElse(sidValue -> sidToTokens.put(sidValue, token),
                    () -> LOGGER.warn("OIDC token of user {} does not have a sid, this will break backchannel logout. Please review OIDC configuration.", tokenInfo.email()));
                return tokenInfo;
            })
            .subscribeOn(Schedulers.fromExecutor(loadExecutor))
            .toFuture();

        cacheToken = Caffeine.newBuilder()
            .ticker(ticker)
            .executor(executor)
            .expireAfterWrite(configuration.expiration())
            .maximumSize(configuration.tokenCacheMaxSize().orElse(DEFAULT_TOKEN_CACHE_MAX_SIZE))
            .removalListener((Token token, TokenInfo tokenInfo, RemovalCause cause) -> {
                if (cause.wasEvicted() && tokenInfo != null) {
                    tokenInfo.sid().ifPresent(sid -> sidToTokens.remove(sid, token));
                }
            })
            .buildAsync(cacheLoader);

        // Not size bounded: an evicted mark would let an in-flight validation of its session succeed after the logout.
        // Entries are small, expire with the token cache, and only the authenticated back-channel logout adds them.
        loggedOutSids = Caffeine.newBuilder()
            .ticker(ticker)
            .executor(executor)
            .expireAfterWrite(configuration.expiration())
            .build();
    }

    @Override
    public Mono<Void> invalidate(Sid sid) {
        // The mark is written before the index is read, and a token is indexed before its mark is checked:
        // a token missed by this snapshot is refused by associatedInformation.
        loggedOutSids.put(sid, true);
        List<Token> snapshot;
        synchronized (sidToTokens) {
            snapshot = List.copyOf(sidToTokens.get(sid));
        }
        return Mono.fromRunnable(() -> cacheToken.synchronous().invalidateAll(snapshot))
            .subscribeOn(Schedulers.boundedElastic())
            .then(Mono.fromRunnable(() -> sidToTokens.removeAll(sid)))
            .then();
    }

    @Override
    public Mono<TokenInfo> associatedInformation(Token token) {
        return Mono.fromFuture(cacheToken.get(token))
            .handle((tokenInfo, sink) -> {
                Optional<Sid> loggedOutSid = tokenInfo.sid().filter(sid -> loggedOutSids.getIfPresent(sid) != null);
                if (loggedOutSid.isPresent()) {
                    sidToTokens.remove(loggedOutSid.get(), token);
                    cacheToken.synchronous().invalidate(token);
                    sink.error(new LoggedOutSessionException(loggedOutSid.get()));
                    return;
                }
                sink.next(tokenInfo);
            });
    }

    @VisibleForTesting
    Optional<Username> getUsernameFromCache(Token token) {
        return Optional.ofNullable(cacheToken.synchronous().getIfPresent(token))
            .map(TokenInfo::email)
            .map(Username::of);
    }
}
