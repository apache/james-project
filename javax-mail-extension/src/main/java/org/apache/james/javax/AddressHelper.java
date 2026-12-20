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
import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Stream;

import jakarta.mail.Address;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import org.apache.james.mime4j.dom.address.AddressList;
import org.apache.james.mime4j.dom.address.Group;
import org.apache.james.mime4j.dom.address.Mailbox;
import org.apache.james.mime4j.field.address.LenientAddressParser;
import org.apache.james.mime4j.util.MimeUtil;

import com.google.common.base.CharMatcher;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;

public class AddressHelper {
    private static final CharMatcher LINE_BREAKS = CharMatcher.anyOf("\r\n");
    // specials of RFC 5322 section 3.2.3
    private static final CharMatcher SPECIALS = CharMatcher.anyOf("()<>[]:;@\\,.\"");
    private static final CharMatcher SPECIALS_BUT_DOT = SPECIALS.and(CharMatcher.isNot('.'));
    private static final CharMatcher CONTROLS = CharMatcher.ascii().and(CharMatcher.javaIsoControl());
    private static final CharMatcher NOT_DOT_ATOM = SPECIALS_BUT_DOT.or(CONTROLS).or(CharMatcher.is(' '));
    private static final CharMatcher NOT_DOMAIN_LITERAL = CharMatcher.anyOf("[]\\ ").or(CONTROLS);

    /**
     * The members of a group, read with the lenient parser of mime4j, as {@link AddressHelper#readMailboxes(String)} does.
     *
     * @throws AddressException when mime4j does not read the address as a single group
     */
    public static InternetAddress[] readGroupMembers(InternetAddress group) throws AddressException {
        Preconditions.checkArgument(group.isGroup(), "'%s' is not a group", group);
        AddressList addresses;
        try {
            addresses = LenientAddressParser.DEFAULT.parseAddressList(MimeUtil.unfold(group.getAddress()));
        } catch (RuntimeException e) {
            throw new AddressException("Unreadable group: " + e.getMessage());
        }
        if (addresses.size() != 1 || !(addresses.get(0) instanceof Group members)) {
            throw new AddressException("Not a group");
        }
        return members.getMailboxes().stream()
            .map(AddressHelper::asInternetAddress)
            .toArray(InternetAddress[]::new);
    }

    /**
     * Reads the mailboxes of a header, the ones of its groups included, with the lenient parser of mime4j. The time it takes
     * is proportional to the length of the header, even when it is malformed.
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
