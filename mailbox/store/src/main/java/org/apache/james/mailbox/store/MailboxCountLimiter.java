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
package org.apache.james.mailbox.store;

import java.time.Duration;
import java.util.concurrent.Semaphore;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxCountLimit;
import org.apache.james.mailbox.exception.TooManyMailboxesException;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.store.mail.MailboxMapper;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

import reactor.core.publisher.Mono;

/**
 * Enforces a {@link MailboxCountLimit} without counting the mailboxes of the account upon each creation, which would make
 * the creation of n mailboxes quadratic: each count allows a share of the remaining mailboxes to be created without
 * counting again. An account found full is also remembered for a short while.
 *
 * Each James node may thus exceed the limit by this share, a tenth of what remained: the closer the limit, the more
 * exact the check.
 */
class MailboxCountLimiter {
    private static final int UNCOUNTED_SHARE = 10;
    private static final int MAX_CACHED_ACCOUNTS = 10_000;
    private static final Duration UNCOUNTED_DURATION = Duration.ofMinutes(1);
    private static final Duration FULL_ACCOUNT_DURATION = Duration.ofSeconds(1);

    private record Account(String namespace, Username user) {
        static Account of(MailboxPath path) {
            return new Account(path.getNamespace(), path.getUser());
        }
    }

    private final MailboxCountLimit limit;
    private final Cache<Account, Semaphore> uncountedCreations = CacheBuilder.newBuilder()
        .maximumSize(MAX_CACHED_ACCOUNTS)
        .expireAfterWrite(UNCOUNTED_DURATION)
        .build();
    private final Cache<Account, Boolean> fullAccounts = CacheBuilder.newBuilder()
        .maximumSize(MAX_CACHED_ACCOUNTS)
        .expireAfterWrite(FULL_ACCOUNT_DURATION)
        .build();

    MailboxCountLimiter(MailboxCountLimit limit) {
        this.limit = limit;
    }

    /**
     * @param path one of the mailboxes to add
     * @param atMost how many mailboxes may be added, eg along with missing parents
     * @param exactly how many mailboxes are added: only computed close to the limit
     */
    Mono<Void> assertCanAdd(MailboxMapper mapper, MailboxPath path, int atMost, Mono<Integer> exactly) {
        if (limit.isUnlimited() || atMost == 0) {
            return Mono.empty();
        }
        Account account = Account.of(path);
        Semaphore uncounted = uncountedCreations.getIfPresent(account);
        if (uncounted != null && uncounted.tryAcquire(atMost)) {
            return Mono.empty();
        }
        if (fullAccounts.getIfPresent(account) != null) {
            return Mono.error(() -> new TooManyMailboxesException(limit.maxMailboxes()));
        }
        return mapper.countMailboxes(account.namespace(), account.user())
            .flatMap(count -> {
                long remaining = limit.maxMailboxes() - count;
                if (remaining >= atMost) {
                    uncountedCreations.put(account, new Semaphore((int) ((remaining - atMost) / UNCOUNTED_SHARE)));
                    return Mono.empty();
                }
                if (remaining <= 0) {
                    fullAccounts.put(account, true);
                    return Mono.error(new TooManyMailboxesException(limit.maxMailboxes()));
                }
                return exactly.filter(added -> added > remaining)
                    .flatMap(added -> Mono.error(new TooManyMailboxesException(limit.maxMailboxes())));
            });
    }

    void onDeletion(MailboxPath path) {
        fullAccounts.invalidate(Account.of(path));
    }
}
