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

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Optional;
import java.util.stream.Stream;

import jakarta.mail.Address;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import org.apache.james.mime4j.util.MimeUtil;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;

public class AddressHelper {
    @VisibleForTesting
    static final int MAX_UNCLOSED_DELIMITERS = 64;
    private static final String OPENING_DELIMITERS = "(<[\"";
    private static final int NOT_FOUND = -1;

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

    public static Stream<String> asStringStream(Address[] addresses) {
        return Arrays.stream(addresses).map(AddressHelper::asString);
    }

    private static String asString(Address address) {
        return MimeUtil.unscrambleHeaderValue(address.toString());
    }
}
