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
package org.apache.james.imap.api.display;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import com.beetstra.jutf7.CharsetProvider;
import com.google.common.base.CharMatcher;

/**
 * This class has some methods included which helps to encode/decode modified UTF7
 */
public class ModifiedUtf7 {
    private static final CharMatcher UNENCODED_CHAR_MATCHER = CharMatcher.isNot('&');

    private static final CharMatcher SHIFTED_CHAR_MATCHER = CharMatcher.inRange(' ', '~').negate().or(CharMatcher.is('&'));
    private static final Pattern SHIFT_SEQUENCE = Pattern.compile("&[A-Za-z0-9+,]++-(?!&)");

    private static final Charset X_MODIFIED_UTF_7_CHARSET = new CharsetProvider().charsetForName("X-MODIFIED-UTF-7");

    /**
     * Decode the given UTF7 encoded <code>String</code>
     * 
     * @param input utf7-encoded value
     * @return decoded value
     * @throws MalformedUtf7Exception when the input holds an invalid modified UTF-7 sequence, non ASCII
     * characters alongside a shift sequence, or is not the canonical encoding of the value it decodes to, nor the one
     * James formerly used for an ampersand
     */
    public static String decodeModifiedUTF7(String input) {
        if (UNENCODED_CHAR_MATCHER.matchesAllOf(input)) {
            return input;
        }
        if (!CharMatcher.ascii().matchesAllOf(input)) {
            // Modified UTF-7 is 7-bit only (RFC3501 section 5.1.3).
            throw new MalformedUtf7Exception(input);
        }
        String decoded = decode(input);
        // The jutf7 decoder is lenient (RFC2152) and accepts eg printable US-ASCII within a shift sequence
        // ("&AGE-" for "a"), which RFC3501 section 5.1.3 forbids. Each value needs a single wire form.
        String canonical = encodeModifiedUTF7(decoded);
        if (!canonical.equals(input) && !canonical.equals(splitShiftedAmpersands(input))) {
            throw new MalformedUtf7Exception(input);
        }
        // Modified UTF-7 encodes UTF-16: an unpaired surrogate is not a character.
        if (hasUnpairedSurrogate(decoded)) {
            throw new MalformedUtf7Exception(input);
        }
        return decoded;
    }

    /**
     * James used to leave an ampersand following encoded characters within their shift sequence: "&AOkAJg-" for "é&",
     * where RFC3501 section 5.1.3 asks for "&AOk-&-". Clients might have kept such names.
     */
    private static String splitShiftedAmpersands(String input) {
        return SHIFT_SEQUENCE.matcher(input)
            .replaceAll(match -> {
                String decoded = decode(match.group());
                if (decoded.startsWith("&") || !SHIFTED_CHAR_MATCHER.matchesAllOf(decoded)) {
                    return match.group();
                }
                return encodeModifiedUTF7(decoded);
            });
    }

    private static boolean hasUnpairedSurrogate(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    private static String decode(String input) {
        try {
            // Charset::decode would replace the malformed sequences.
            return X_MODIFIED_UTF_7_CHARSET.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(input.getBytes(StandardCharsets.US_ASCII)))
                .toString();
        } catch (CharacterCodingException e) {
            throw new MalformedUtf7Exception(input, e);
        }
    }

    /**
     * Encode the given <code>String</code> to modified UTF7. 
     * See RFC3501 for more details
     * 
     * @param input
     * @return utf7-encoded value
     */
    public static String encodeModifiedUTF7(String input) {
        ByteBuffer encode = X_MODIFIED_UTF_7_CHARSET.encode(input);
        return new String(encode.array(), 0, encode.remaining());
    }
}
