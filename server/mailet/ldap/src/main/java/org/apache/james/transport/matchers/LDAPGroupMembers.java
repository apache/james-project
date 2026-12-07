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

package org.apache.james.transport.matchers;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import jakarta.mail.internet.AddressException;

import org.apache.james.core.MailAddress;
import org.apache.james.user.ldap.LdapRepositoryConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.unboundid.ldap.sdk.Attribute;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResultEntry;

/**
 * The addresses of every member of a group. Resolving them costs one LDAP request per member: the result is kept for
 * {@link #CACHE_DURATION} so that matching a mail usually costs no LDAP request.
 */
class LDAPGroupMembers {
    private static final Logger LOGGER = LoggerFactory.getLogger(LDAPGroupMembers.class);
    private static final String MEMBER = "member";
    private static final String RANGE_OPTION = "range=";
    // Bounds the requests for a group returned by ranges, should a server keep answering with the same range
    private static final int MAX_RANGE_REQUESTS = 1000;
    static final Duration CACHE_DURATION = Duration.ofMinutes(1);
    // Failures specific to a member entry, any other one fails the whole load
    private static final Set<ResultCode> SKIPPABLE_MEMBER_FAILURES = ImmutableSet.of(
        ResultCode.NO_SUCH_OBJECT,
        ResultCode.INSUFFICIENT_ACCESS_RIGHTS,
        ResultCode.INVALID_DN_SYNTAX);

    private final LDAPConnectionPool ldapConnectionPool;
    private final LdapRepositoryConfiguration configuration;
    private final String groupDN;
    private final Supplier<Set<MailAddress>> members;

    LDAPGroupMembers(LDAPConnectionPool ldapConnectionPool, LdapRepositoryConfiguration configuration, String groupDN) {
        this.ldapConnectionPool = ldapConnectionPool;
        this.configuration = configuration;
        this.groupDN = groupDN;
        this.members = Suppliers.memoizeWithExpiration(this::load, CACHE_DURATION);
    }

    Set<MailAddress> get() {
        return members.get();
    }

    /**
     * Member entries that cannot be read (missing, not accessible, invalid DN), that lack the user id attribute, or whose user id is not a mail address are
     * skipped.
     */
    private Set<MailAddress> load() {
        List<String> memberDNs;
        try {
            memberDNs = memberDNs();
        } catch (LDAPException e) {
            throw new RuntimeException("Failed searching LDAP", e);
        }

        return memberDNs.stream()
            .flatMap(this::memberEntry)
            .flatMap(this::userId)
            .flatMap(LDAPGroupMembers::asMailAddress)
            .collect(ImmutableSet.toImmutableSet());
    }

    /**
     * Every value of the member attribute, its name being matched ignoring its case. Large groups may be returned by
     * ranges (eg Active Directory returns member;range=0-1499): the following ranges are then requested until the last
     * one (member;range=x-*).
     */
    @VisibleForTesting
    List<String> memberDNs() throws LDAPException {
        SearchResultEntry groupEntry = ldapConnectionPool.getEntry(groupDN, MEMBER);
        if (groupEntry == null) {
            return ImmutableList.of();
        }
        String[] values = groupEntry.getAttributeValues(MEMBER);
        if (values != null) {
            return ImmutableList.copyOf(values);
        }

        ImmutableList.Builder<String> memberDNs = ImmutableList.builder();
        Optional<Attribute> rangedMembers = rangedMembers(groupEntry);
        int requests = 1;
        long requestedStart = 0;
        while (rangedMembers.isPresent()) {
            Attribute members = rangedMembers.get();
            Optional<Range> range = Range.parse(members);
            if (range.isEmpty() || range.get().start() != requestedStart) {
                // A gap, a repeated range or an unreadable one: the following members cannot be read reliably
                LOGGER.warn("The members of {} were requested from {} but {} was returned, ignoring the following members",
                    groupDN, requestedStart, members.getName());
                break;
            }
            memberDNs.add(members.getValues());
            if (range.get().isLast()) {
                break;
            }
            if (requests >= MAX_RANGE_REQUESTS) {
                LOGGER.warn("Stopped reading the members of {} after {} requests, last range read: {}", groupDN, requests, members.getName());
                break;
            }
            requests++;
            requestedStart = range.get().end() + 1;
            rangedMembers = Optional.ofNullable(ldapConnectionPool.getEntry(groupDN, MEMBER + ";" + RANGE_OPTION + requestedStart + "-*"))
                .flatMap(LDAPGroupMembers::rangedMembers);
        }
        return memberDNs.build();
    }

    private static Optional<Attribute> rangedMembers(SearchResultEntry entry) {
        return entry.getAttributes().stream()
            .filter(attribute -> attribute.getBaseName().equalsIgnoreCase(MEMBER))
            .filter(attribute -> rangeOption(attribute).isPresent())
            .findFirst();
    }

    private static Optional<String> rangeOption(Attribute attribute) {
        return attribute.getOptions().stream()
            .filter(option -> option.toLowerCase(Locale.US).startsWith(RANGE_OPTION))
            .map(option -> option.substring(RANGE_OPTION.length()))
            .findFirst();
    }

    /**
     * A range of values: start-end, the last one being start-*. The end is never before the start, and stays below
     * Integer.MAX_VALUE so that the following range can be requested.
     */
    private record Range(long start, long end) {
        private static final long LAST = -1;

        static Optional<Range> parse(Attribute attribute) {
            return rangeOption(attribute).flatMap(Range::parse);
        }

        static Optional<Range> parse(String range) {
            int separator = range.indexOf('-');
            if (separator <= 0) {
                return Optional.empty();
            }
            try {
                long start = Long.parseLong(range.substring(0, separator));
                String endPart = range.substring(separator + 1);
                if (endPart.equals("*")) {
                    return Optional.of(new Range(start, LAST)).filter(r -> start >= 0);
                }
                long end = Long.parseLong(endPart);
                if (start < 0 || end < start || end >= Integer.MAX_VALUE) {
                    return Optional.empty();
                }
                return Optional.of(new Range(start, end));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }

        boolean isLast() {
            return end == LAST;
        }
    }

    private Stream<SearchResultEntry> memberEntry(String memberDN) {
        try {
            return Optional.ofNullable(ldapConnectionPool.getEntry(memberDN, configuration.getReturnedAttributes())).stream();
        } catch (LDAPException e) {
            if (!SKIPPABLE_MEMBER_FAILURES.contains(e.getResultCode())) {
                // The server is unavailable: failing keeps the partial members from being cached
                throw new RuntimeException("Failed reading the entry of group member " + memberDN + " of " + groupDN, e);
            }
            LOGGER.info("Could not read the entry of group member {} of {}, skipping it", memberDN, groupDN, e);
            return Stream.empty();
        }
    }

    private Stream<String> userId(SearchResultEntry memberEntry) {
        String userId = memberEntry.getAttributeValue(configuration.getUserIdAttribute());
        if (userId == null) {
            LOGGER.info("Group member {} has no {} attribute, skipping it", memberEntry.getDN(), configuration.getUserIdAttribute());
            return Stream.empty();
        }
        return Stream.of(userId);
    }

    private static Stream<MailAddress> asMailAddress(String userId) {
        try {
            return Stream.of(new MailAddress(userId));
        } catch (AddressException e) {
            LOGGER.info("Group member {} is not a mail address, skipping it", userId);
            return Stream.empty();
        }
    }
}
