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

package org.apache.james.javax;

import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Optional;
import java.util.Optional;
import java.util.stream.Stream;

import jakarta.mail.Address;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import org.apache.james.mime4j.dom.address.AddressList;
import org.apache.james.mime4j.dom.address.Mailbox;
import org.apache.james.mime4j.field.address.LenientAddressParser;
import org.apache.james.mime4j.util.MimeUtil;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;

public class AddressHelper {
    @VisibleForTesting
    static final int MAX_UNCLOSED_DELIMITERS = 64;
    private static final String OPENING_DELIMITERS = "(<[\"";
    private static final int NOT_FOUND = -1;
    private static final CharMatcher LINE_BREAKS = CharMatcher.anyOf("\r\n");
    // specials of RFC 5322 section 3.2.3
    private static final CharMatcher SPECIALS = CharMatcher.anyOf("()<>[]:;@\\,.\"");
    private static final CharMatcher SPECIALS_BUT_DOT = SPECIALS.and(CharMatcher.isNot('.'));
    private static final CharMatcher CONTROLS = CharMatcher.ascii().and(CharMatcher.javaIsoControl());
    private static final CharMatcher NOT_DOT_ATOM = SPECIALS_BUT_DOT.or(CONTROLS).or(CharMatcher.is(' '));
    private static final CharMatcher NOT_DOMAIN_LITERAL = CharMatcher.anyOf("[]\\ ").or(CONTROLS);

    /**
     * Parses the addresses of a header, without failing on the malformed ones.
     *
     * The non strict parsing of {@link InternetAddress} starts again after each delimiter that is not closed, hence reads the
     * rest of the header as many times. Headers with many delimiters that are not closed are thus parsed by parts ending with
     * an address.
     *
     * The result can then differ from the one of the non strict parsing of the whole header: a group on several parts only has
     * its first members, the other ones being given on their own, and an address following another one without separator can
     * keep its display name.
     */
    public static InternetAddress[] parseHeader(String header) throws AddressException {
        if (CharMatcher.anyOf(OPENING_DELIMITERS).countIn(header) < MAX_UNCLOSED_DELIMITERS) {
            return InternetAddress.parseHeader(header, false);
        }
        int[] closingPositions = closingPositions(header);
        ImmutableList.Builder<InternetAddress> addresses = ImmutableList.builder();
        int start = 0;
        while (start < header.length()) {
            Part part = firstPart(header, start, closingPositions);
            String value = header.substring(start, part.end());
            addresses.add(InternetAddress.parseHeader(part.endsInGroup() ? value + ";" : value, false));
            start = part.end();
        }
        return addresses.build().toArray(InternetAddress[]::new);
    }

    /**
     * Same as {@link InternetAddress#getGroup(boolean)}, the members being parsed by {@link AddressHelper#parseHeader(String)}.
     */
    public static InternetAddress[] parseGroup(InternetAddress group) throws AddressException {
        Preconditions.checkArgument(group.isGroup(), "'%s' is not a group", group);
        String address = group.getAddress();
        return parseHeader(address.substring(address.indexOf(':') + 1, address.length() - 1));
    }

    private record Part(int end, boolean endsInGroup) {
    }

    // The part ends between two addresses, if possible out of a group and after a separator
    private static Part firstPart(String header, int start, int[] closingPositions) {
        int unclosedDelimiters = 0;
        boolean inGroup = false;
        Optional<Part> betweenAddresses = Optional.empty();
        Optional<Part> betweenMembers = Optional.empty();
        Optional<Part> afterBracket = Optional.empty();
        for (int i = start; i < header.length(); i++) {
            char c = header.charAt(i);
            if (OPENING_DELIMITERS.indexOf(c) >= 0) {
                if (closingPositions[i] != NOT_FOUND) {
                    i = closingPositions[i];
                    afterBracket = c == '<' ? Optional.of(new Part(i + 1, inGroup)) : afterBracket;
                } else if (++unclosedDelimiters == MAX_UNCLOSED_DELIMITERS) {
                    return Stream.of(betweenAddresses, betweenMembers, afterBracket)
                        .flatMap(Optional::stream)
                        .findFirst()
                        .orElse(new Part(i + 1, inGroup));
                }
            } else if (c == ':') {
                inGroup = true;
            } else if (c == ',' && inGroup) {
                betweenMembers = Optional.of(new Part(i + 1, true));
            } else if (c == ',' || c == ';') {
                inGroup = false;
                betweenAddresses = Optional.of(new Part(i + 1, false));
            }
        }
        return new Part(header.length(), false);
    }

    /**
     * The position of the character closing each opening delimiter, as {@link InternetAddress} looks for it: comments are
     * nested, and the brackets of an address can hold quotes.
     */
    private static int[] closingPositions(String header) {
        int[] result = new int[header.length()];
        Deque<Integer> closingParentheses = new ArrayDeque<>();
        int closingQuote = NOT_FOUND;
        int closingSquareBracket = NOT_FOUND;
        int closingBracket = NOT_FOUND;
        int closingBracketAfterQuote = NOT_FOUND;
        for (int i = header.length() - 1; i >= 0; i--) {
            char c = header.charAt(i);
            boolean escaped = c != '\\' && isEscaped(header, i);
            switch (c) {
                case '(' -> {
                    result[i] = closingParentheses.isEmpty() ? NOT_FOUND : closingParentheses.peek();
                    if (!escaped) {
                        closingParentheses.poll();
                    }
                }
                case '[' -> result[i] = closingSquareBracket;
                case '<' -> result[i] = closingBracket;
                case '"' -> {
                    result[i] = closingQuote;
                    if (!escaped) {
                        closingQuote = i;
                        int swapped = closingBracket;
                        closingBracket = closingBracketAfterQuote;
                        closingBracketAfterQuote = swapped;
                    }
                }
                case ')' -> {
                    if (!escaped) {
                        closingParentheses.push(i);
                    }
                }
                case ']' -> closingSquareBracket = escaped ? closingSquareBracket : i;
                case '>' -> closingBracket = escaped ? closingBracket : i;
                default -> {
                }
            }
        }
        return result;
    }

    private static boolean isEscaped(String header, int position) {
        int firstBackslash = position;
        while (firstBackslash > 0 && header.charAt(firstBackslash - 1) == '\\') {
            firstBackslash--;
        }
        return (position - firstBackslash) % 2 == 1;
    }

    /**
     * Reads the mailboxes of a header, the ones of its groups included, with the lenient parser of mime4j. The time it takes
     * is proportional to the length of the header, even when it is malformed.
     *
     * Not meant for authorization checks, see {@link AddressHelper#parseHeader(String)} and
     * {@link AddressHelper#parseGroup(InternetAddress)}.
     */
    public static InternetAddress[] readMailboxes(String header) {
        return mailboxes(header)
            .map(AddressHelper::asInternetAddress)
            .toArray(InternetAddress[]::new);
    }

    /**
     * Same as {@link AddressHelper#readMailboxes(String)}, each mailbox being written as <code>name &lt;address&gt;</code>.
     *
     * The name is decoded, and quoted when it holds special characters, as reading the result again requires.
     */
    public static Stream<String> readMailboxesAsStrings(String header) {
        return mailboxes(header).map(AddressHelper::asString);
    }

    /**
     * Same as {@link AddressHelper#readMailboxesAsStrings(String)} for a value that holds a single address: empty for a group, a
     * list of addresses or a name without address.
     */
    public static Optional<String> readSingleAddressAsString(String value) {
        AddressList addresses = LenientAddressParser.DEFAULT.parseAddressList(MimeUtil.unfold(value));
        if (addresses.size() == 1 && addresses.get(0) instanceof Mailbox mailbox
                && (mailbox.getDomain() != null || mailbox.getName() != null)) {
            return Optional.of(asString(mailbox));
        }
        return Optional.empty();
    }

    private static Stream<Mailbox> mailboxes(String header) {
        return LenientAddressParser.DEFAULT.parseAddressList(MimeUtil.unfold(header))
            .flatten()
            .stream();
    }

    private static String asString(Mailbox mailbox) {
        String name = withoutLineBreaks(Strings.nullToEmpty(mailbox.getName()));
        String address = asAddress(mailbox);
        if (!name.isEmpty()) {
            return quoteUnless(SPECIALS.matchesNoneOf(name), name) + " <" + address + ">";
        }
        if (SPECIALS_BUT_DOT.and(CharMatcher.isNot('@')).matchesNoneOf(address)) {
            return address;
        }
        return "<" + address + ">";
    }

    // mime4j gives the local part without its quotes, and reads more than a domain after the @ of a malformed address: such an
    // address is quoted as a whole, to be read again as a single address that is not another one
    private static String asAddress(Mailbox mailbox) {
        if (mailbox.getDomain() == null) {
            // Most often a name without address
            String name = decode(Strings.nullToEmpty(mailbox.getLocalPart()));
            return quoteUnless(isPhrase(name), name);
        }
        String localPart = withoutLineBreaks(Strings.nullToEmpty(mailbox.getLocalPart()));
        String domain = withoutLineBreaks(mailbox.getDomain());
        if (isDomain(domain)) {
            return quoteUnless(isDotAtom(localPart), localPart) + "@" + domain;
        }
        return quoteUnless(false, decode(localPart + "@" + domain));
    }

    // mime4j only decodes the names followed by an address
    private static String decode(String value) {
        return withoutLineBreaks(MimeUtil.unscrambleHeaderValue(value));
    }

    // A name given without address
    private static boolean isPhrase(String value) {
        return SPECIALS_BUT_DOT.or(CONTROLS).matchesNoneOf(value)
            && CharMatcher.is(' ').trimAndCollapseFrom(value, ' ').equals(value);
    }

    private static boolean isDotAtom(String value) {
        return NOT_DOT_ATOM.matchesNoneOf(value)
            && !value.isEmpty()
            && !value.startsWith(".")
            && !value.endsWith(".")
            && !value.contains("..");
    }

    private static boolean isDomain(String value) {
        if (value.startsWith("[") && value.endsWith("]") && value.length() > 1) {
            return NOT_DOMAIN_LITERAL.matchesNoneOf(value.substring(1, value.length() - 1));
        }
        return NOT_DOT_ATOM.matchesNoneOf(value);
    }

    private static String quoteUnless(boolean condition, String value) {
        if (condition) {
            return value;
        }
        return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static String withoutLineBreaks(String value) {
        return LINE_BREAKS.trimAndCollapseFrom(value, ' ');
    }

    private static InternetAddress asInternetAddress(Mailbox mailbox) {
        try {
            InternetAddress address = new InternetAddress();
            address.setAddress(asAddress(mailbox));
            address.setPersonal(mailbox.getName(), StandardCharsets.UTF_8.name());
            return address;
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 is always supported", e);
        }
    }

    public static Stream<String> asStringStream(Address[] addresses) {
        return Arrays.stream(addresses).map(AddressHelper::asString);
    }

    private static String asString(Address address) {
        return MimeUtil.unscrambleHeaderValue(address.toString());
    }
}
