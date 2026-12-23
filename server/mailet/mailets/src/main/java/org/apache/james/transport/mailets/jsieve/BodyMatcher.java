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
package org.apache.james.transport.mailets.jsieve;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UnsupportedEncodingException;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.Collection;
import java.util.List;

import org.apache.james.mime4j.MimeException;
import org.apache.james.mime4j.io.MaxHeaderLengthLimitException;
import org.apache.james.mime4j.stream.EntityState;
import org.apache.james.mime4j.stream.MimeConfig;
import org.apache.james.mime4j.stream.MimeTokenStream;
import org.apache.jsieve.comparators.AsciiCasemap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;

/**
 * Tells whether any phrase of a Sieve key list (RFC 5228 section 2.7.1) is contained in a message, compared with
 * i;ascii-casemap. The message is read once and each phrase prepared once, and the message is not held in memory.
 */
class BodyMatcher {
    private static final Logger LOGGER = LoggerFactory.getLogger(BodyMatcher.class);
    private static final int CHUNK_SIZE = 8192;

    /**
     * Knuth-Morris-Pratt search of one phrase: linear, and its state carries from one chunk to the next.
     */
    private static class PhraseMatcher {
        private final char[] phrase;
        private final int[] borders;
        private int matched;

        PhraseMatcher(String phrase) {
            this.phrase = AsciiCasemap.toAsciiUpperCase(phrase).toCharArray();
            this.borders = borders(this.phrase);
            this.matched = 0;
        }

        /**
         * For each prefix of the phrase, the length of its longest proper prefix that is also its suffix.
         */
        private static int[] borders(char[] phrase) {
            int[] borders = new int[phrase.length];
            int border = 0;
            for (int i = 1; i < phrase.length; i++) {
                while (border > 0 && phrase[i] != phrase[border]) {
                    border = borders[border - 1];
                }
                if (phrase[i] == phrase[border]) {
                    border++;
                }
                borders[i] = border;
            }
            return borders;
        }

        boolean isEmpty() {
            return phrase.length == 0;
        }

        void reset() {
            matched = 0;
        }

        boolean matches(char[] upperCaseChunk, int length) {
            int current = matched;
            for (int i = 0; i < length; i++) {
                char c = upperCaseChunk[i];
                while (current > 0 && phrase[current] != c) {
                    current = borders[current - 1];
                }
                if (phrase[current] == c) {
                    current++;
                    if (current == phrase.length) {
                        return true;
                    }
                }
            }
            matched = current;
            return false;
        }
    }

    private final List<PhraseMatcher> phrases;
    private final char[] chunk;

    BodyMatcher(List<String> phrases) {
        this.phrases = phrases.stream()
            .map(PhraseMatcher::new)
            .collect(ImmutableList.toImmutableList());
        this.chunk = new char[CHUNK_SIZE];
    }

    /**
     * Searches the content as it is, MIME structure and encodings included.
     */
    boolean matchesRaw(InputStream content) throws IOException {
        return matches(new InputStreamReader(content, StandardCharsets.UTF_8));
    }

    /**
     * Searches the decoded parts of the given content types. A match never spans two parts.
     */
    boolean matchesParts(InputStream message, Collection<String> contentTypes) throws IOException, MimeException {
        // Body lines are not bounded, but header fields are
        MimeTokenStream parser = new MimeTokenStream(MimeConfig.custom()
            .setMaxLineLen(-1)
            .setMaxHeaderLen(MimeConfig.PERMISSIVE.getMaxHeaderLen())
            .build());
        try {
            parser.parse(message);
            for (EntityState state = parser.next(); state != EntityState.T_END_OF_STREAM; state = parser.next()) {
                if (isBody(state) && contentTypes.contains(parser.getBodyDescriptor().getMimeType()) && matchesBody(parser)) {
                    return true;
                }
            }
        } catch (IllegalCharsetNameException | UnsupportedCharsetException | IllegalStateException | MaxHeaderLengthLimitException e) {
            LOGGER.warn("Cannot read MIME body, ending the search", e);
        }
        return false;
    }

    private boolean isBody(EntityState state) {
        return state == EntityState.T_BODY || state == EntityState.T_PREAMBLE || state == EntityState.T_EPILOGUE;
    }

    private boolean matchesBody(MimeTokenStream parser) throws IOException {
        try (Reader reader = bodyReader(parser)) {
            return matches(reader);
        }
    }

    private Reader bodyReader(MimeTokenStream parser) {
        try {
            return parser.getReader();
        } catch (UnsupportedEncodingException e) {
            LOGGER.debug("Unknown body charset, read as US-ASCII", e);
            return new InputStreamReader(parser.getDecodedInputStream(), StandardCharsets.US_ASCII);
        }
    }

    private boolean hasEmptyPhrase() {
        return phrases.stream().anyMatch(PhraseMatcher::isEmpty);
    }

    private boolean matches(Reader reader) throws IOException {
        if (hasEmptyPhrase()) {
            return true;
        }
        phrases.forEach(PhraseMatcher::reset);
        int length;
        while ((length = reader.read(chunk)) != -1) {
            toAsciiUpperCase(length);
            for (PhraseMatcher phrase : phrases) {
                if (phrase.matches(chunk, length)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void toAsciiUpperCase(int length) {
        for (int i = 0; i < length; i++) {
            char c = chunk[i];
            if (c >= 'a' && c <= 'z') {
                chunk[i] = (char) (c - ('a' - 'A'));
            }
        }
    }
}
