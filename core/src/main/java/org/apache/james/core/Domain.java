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

package org.apache.james.core;

import java.io.Serializable;
import java.net.IDN;
import java.util.Locale;
import java.util.Objects;

import jakarta.annotation.Nonnull;

import com.google.common.base.CharMatcher;
import com.google.common.base.Preconditions;
import com.google.common.net.InetAddresses;

public class Domain implements Serializable, Comparable<Domain> {
    // The value of the released versions (3.9.1 and before): keeps reading the domains they serialized
    private static final long serialVersionUID = 2784306301174856179L;
    private static final CharMatcher DASH_MATCHER = CharMatcher.anyOf("-_");
    private static final CharMatcher DIGIT_MATCHER = CharMatcher.inRange('0', '9');
    private static final CharMatcher PART_CHAR_MATCHER = new CharMatcher() {
        @Override
        public boolean matches(char c) {
            return Character.isLetterOrDigit(c) || '-' == c || '_' == c || '.' == c;
        }
    };

    public static final Domain LOCALHOST = Domain.of("localhost");
    public static final int MAXIMUM_DOMAIN_LENGTH = 253;

    /**
     * Whether {@code s} is pure US-ASCII. Defined here rather than in
     * {@link MailAddress} -- which exposes it as public API -- because
     * {@code Domain} must not depend on {@code MailAddress}: the two would
     * then initialise each other, and {@link #LOCALHOST} is built in this
     * class's static initialiser.
     */
    static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                return false;
            }
        }
        return true;
    }

    private static String removeBrackets(String domainName) {
        if (!(domainName.startsWith("[") && domainName.endsWith("]"))) {
            return domainName;
        }
        return domainName.substring(1, domainName.length() - 1);
    }

    /**
     * java.net.IDN implements IDNA2003, that maps the "deviation" characters of UTS 46 (sharp s, final sigma, zero width
     * joiner and non-joiner) while IDNA2008 keeps them: faß.de would be turned into fass.de, another domain. Refuse
     * them rather than silently changing the domain. The capital sharp s is included as it lower-cases to a sharp s.
     */
    private static final String IDNA_DEVIATIONS = new String(new int[] {0x00DF, 0x1E9E, 0x03C2, 0x200C, 0x200D}, 0, 5);

    static boolean containsIdnaDeviation(String domain) {
        return domain.codePoints().anyMatch(codePoint -> IDNA_DEVIATIONS.indexOf(codePoint) >= 0);
    }

    public static Domain of(String domain) {
        Preconditions.checkNotNull(domain, "Domain can not be null");
        Preconditions.checkArgument(domain.length() <= MAXIMUM_DOMAIN_LENGTH,
            "Domain name length should not exceed %s characters", MAXIMUM_DOMAIN_LENGTH);

        String withoutBrackets = removeBrackets(domain);
        String domainWithoutBrackets;
        if (isAscii(withoutBrackets)) {
            // RFC 3490 4.1: ToASCII skips both nameprep and Punycode when the
            // input is already all-ASCII and hands it back unchanged, so IDN
            // would only cost time here -- and it is on the path of every
            // address James parses. The empty-label and length checks it also
            // performs are done below by assertValidPart anyway.
            domainWithoutBrackets = withoutBrackets;
        } else {
            Preconditions.checkArgument(!containsIdnaDeviation(withoutBrackets),
                "Domain '%s' holds a character that IDNA2003 and IDNA2008 resolve to different domains", domain);
            try {
                // Lower-case before IDNA: asString() is lower-cased with the current Unicode tables, which know
                // more case mappings than IDNA2003 does (eg U+04C0 -> U+04CF). Validating the lower-cased form
                // ensures that asString() parses back.
                domainWithoutBrackets = IDN.toASCII(withoutBrackets.toLowerCase(Locale.US), IDN.ALLOW_UNASSIGNED);
            } catch (IllegalArgumentException e) {
                // IDN.toASCII's own message can be cryptic ("Empty label is
                // not a legal name", "A prohibited code point was found in
                // the input..."). Let's save wear and tear on the poor
                // developer's brain.
                throw new IllegalArgumentException(
                    "Domain '" + domain + "' is invalid according to IDNA: " + e.getMessage(), e);
            }
        }
        Preconditions.checkArgument(PART_CHAR_MATCHER.matchesAllOf(domainWithoutBrackets),
                                    "Domain parts ASCII chars must be a-z A-Z 0-9 - or _ in %s", domain);

        String lowerCaseDomain = domainWithoutBrackets.toLowerCase(Locale.US);
        if (lowerCaseDomain.startsWith("xn--") ||
            lowerCaseDomain.contains(".xn--")) {
            domainWithoutBrackets = IDN.toUnicode(lowerCaseDomain);
            Preconditions.checkArgument(!domainWithoutBrackets.startsWith("xn--") &&
                                        !domainWithoutBrackets.contains(".xn--"),
                                        "A-label could not be decoded to Unicode in %s", domain);
            assertLowerCasedFormParsesBack(domainWithoutBrackets, domain);
        }

        int pos = 0;
        int nextDot = domainWithoutBrackets.indexOf('.');

        while (nextDot > -1) {
            if (pos + 1 > domainWithoutBrackets.length()) {
                throw new IllegalArgumentException("Last domain part should not be empty in " + domain);
            }
            Domain.assertValidPart(domainWithoutBrackets, pos, nextDot);
            pos = nextDot + 1;
            nextDot = domainWithoutBrackets.indexOf('.', pos);
        }
        Domain.assertValidPart(domainWithoutBrackets, pos, domainWithoutBrackets.length());
        assertValidLastPart(domainWithoutBrackets, pos);
        return new Domain(domainWithoutBrackets);
    }

    // IDN.toUnicode leaves capitals unknown to IDNA2003 untouched (eg U+13A0) while asString() lower-cases them with
    // the current Unicode tables: same check as for the Unicode input, so that asString() parses back.
    private static void assertLowerCasedFormParsesBack(String decodedDomain, String domain) {
        String lowerCased = decodedDomain.toLowerCase(Locale.US);
        if (!lowerCased.equals(decodedDomain)) {
            String roundTrip = IDN.toUnicode(IDN.toASCII(lowerCased, IDN.ALLOW_UNASSIGNED));
            Preconditions.checkArgument(!roundTrip.startsWith("xn--") && !roundTrip.contains(".xn--"),
                "Domain '%s' is invalid according to IDNA once lower-cased", domain);
        }
    }

    private static void assertValidPart(String domainPart, int begin, int end) {
        Preconditions.checkArgument(begin != end, "Domain part should not be empty");
        Preconditions.checkArgument(!DASH_MATCHER.matches(domainPart.charAt(begin)), "Domain part should not start with '-' or '_'");
        Preconditions.checkArgument(!DASH_MATCHER.matches(domainPart.charAt(end - 1)), "Domain part should not end with '-' or '_'");
        Preconditions.checkArgument(end - begin <= 63, "Domain part should not not exceed 63 characters");
    }

    private static void assertValidLastPart(String domainPart, int pos) {
        boolean onlyDigits = DIGIT_MATCHER.matches(domainPart.charAt(pos));
        boolean invalid = onlyDigits && !validIPAddress(domainPart);
        Preconditions.checkArgument(!invalid, "The last domain part must not start with 0-9");
    }

    private static boolean validIPAddress(String value) {
        try {
            InetAddresses.forString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @Nonnull
    private final String domainName;
    @Nonnull
    private final String normalizedDomainName;

    protected Domain(String domainName) {
        this.domainName = domainName;
        this.normalizedDomainName = removeBrackets(domainName.toLowerCase(Locale.US));
    }

    public String name() {
        return domainName;
    }

    public String asString() {
        return normalizedDomainName;
    }

    @Override
    public final boolean equals(Object o) {
        if (o instanceof Domain) {
            Domain domain = (Domain) o;
            return Objects.equals(normalizedDomainName, domain.normalizedDomainName);
        }
        return false;
    }

    @Override
    public final int hashCode() {
        return normalizedDomainName.hashCode();
    }

    @Override
    public final int compareTo(Domain other) {
        return normalizedDomainName.compareTo(other.normalizedDomainName);
    }

    @Override
    public String toString() {
        return "Domain : " + domainName;
    }

}
