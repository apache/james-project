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

package org.apache.james.imap.decode;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import jakarta.mail.Flags;

import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.james.imap.api.ImapConstants;
import org.apache.james.imap.api.Tag;
import org.apache.james.imap.api.display.HumanReadableText;
import org.apache.james.imap.api.display.MalformedUtf7Exception;
import org.apache.james.imap.api.display.ModifiedUtf7;
import org.apache.james.imap.api.message.IdRange;
import org.apache.james.imap.api.message.PartialRange;
import org.apache.james.imap.api.message.UidRange;
import org.apache.james.imap.api.message.request.DayMonthYear;
import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.api.process.SearchResUtil;
import org.apache.james.imap.message.Literal;
import org.apache.james.mailbox.MessageUid;

import com.google.common.base.Ascii;
import com.google.common.base.CharMatcher;

/**
 * Wraps the client input reader with a bunch of convenience methods, allowing
 * lookahead=1 on the underlying character stream. TODO need to look at encoding
 */
public abstract class ImapRequestLineReader {
    private static final String UTF8_APPEND_DATA_KEYWORD = "UTF8";
    // Literals read as strings (mailbox names, patterns, search strings...) are loaded in memory: messages are not
    public static final int MAX_STRING_LITERAL_SIZE = 8 * 1024;

    public record LiteralHeader(long size, boolean synchronizing, boolean continuationSent, boolean sizeAccepted) {
        public boolean isSentByTheClient() {
            return !synchronizing || continuationSent;
        }
    }

    /**
     * Provides the ability to ensure characters are part of a permitted set.
     */
    public interface CharacterValidator {
        /**
         * Validates the supplied character.
         *
         * @param chr
         *            The character to validate.
         * @return <code>true</code> if chr is valid, <code>false</code> if not.
         */
        boolean isValid(char chr);
    }

    /**
     * Verifies subsequent characters match a specified string
     */
    public static class StringMatcherCharacterValidator implements CharacterValidator {
        public static StringMatcherCharacterValidator ignoreCase(String expectedString) {
            return new StringMatcherCharacterValidator(expectedString);
        }

        static boolean asciiEqualsIgnoringCase(Character c1, Character c2) {
            return Character.toUpperCase(c1) == Character.toUpperCase(c2);
        }

        private final String expectedString;
        private int position = 0;

        private StringMatcherCharacterValidator(String expectedString) {
            this.expectedString = expectedString;
        }

        /**
         * Verifies whether the next character is valid or not.
         *
         * This call will mutate StringValidator internal state, making it progress to following character validation.
         */
        @Override
        public boolean isValid(char chr) {
            if (position >= expectedString.length()) {
                return false;
            } else {
                return asciiEqualsIgnoringCase(chr, expectedString.charAt(position++));
            }
        }
    }

    public static class NoopCharValidator implements CharacterValidator {
        public static CharacterValidator INSTANCE = new NoopCharValidator();

        @Override
        public boolean isValid(char chr) {
            return true;
        }
    }

    public static class AtomCharValidator implements CharacterValidator {
        public static CharacterValidator INSTANCE = new AtomCharValidator();

        @Override
        public boolean isValid(char chr) {
            return (isCHAR(chr) && !isAtomSpecial(chr) && !isListWildcard(chr) && !isQuotedSpecial(chr));
        }

        private boolean isAtomSpecial(char chr) {
            return (chr == '(' || chr == ')' || chr == '{' || chr == ' ' || chr == Character.CONTROL);
        }
    }

    /**
     * flag = "\" atom / atom: ATOM-CHARs, the backslash being accepted to introduce system flags.
     */
    public static class FlagCharValidator extends AtomCharValidator {
        public static CharacterValidator INSTANCE = new FlagCharValidator();

        @Override
        public boolean isValid(char chr) {
            return chr == '\\' || super.isValid(chr);
        }
    }

    public static class TagCharValidator extends AtomCharValidator {
        public static CharacterValidator INSTANCE = new TagCharValidator();

        @Override
        public boolean isValid(char chr) {
            if (chr == '+') {
                return false;
            }
            return super.isValid(chr);
        }
    }

    public static class MessageSetCharValidator implements CharacterValidator {
        public static CharacterValidator INSTANCE = new MessageSetCharValidator();

        @Override
        public boolean isValid(char chr) {
            return (isDigit(chr) || chr == ':' || chr == '*' || chr == ',');
        }

        private boolean isDigit(char chr) {
            return '0' <= chr && chr <= '9';
        }
    }

    public static class PartialRangeCharValidator implements CharacterValidator {
        public static CharacterValidator INSTANCE = new PartialRangeCharValidator();

        @Override
        public boolean isValid(char chr) {
            return (isDigit(chr) || chr == ':' || chr == '-');
        }

        private boolean isDigit(char chr) {
            return '0' <= chr && chr <= '9';
        }
    }

    /**
     * Decodes contents of a quoted string. Charset aware. One shot, not thread
     * safe.
     */
    private static class QuotedStringDecoder {
        /** Decoder suitable for charset */
        private final CharsetDecoder decoder;

        /** byte buffer will be filled then flushed to character buffer */
        private final ByteBuffer buffer;

        /** character buffer may be dynamically resized */
        CharBuffer charBuffer;

        public QuotedStringDecoder(Charset charset) {
            decoder = charset.newDecoder();
            buffer = ByteBuffer.allocate(QUOTED_BUFFER_INITIAL_CAPACITY);
            charBuffer = CharBuffer.allocate(QUOTED_BUFFER_INITIAL_CAPACITY);
        }

        public String decode(ImapRequestLineReader request) throws DecodingException {
            try {
                decoder.reset();
                char next = request.nextChar();
                while (next != '"') {
                    if (next == '\r' || next == '\n') {
                        // RFC 9051 section 4.3: a quoted string can not span several lines
                        throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Unterminated quoted string");
                    }
                    // fill up byte buffer before decoding
                    if (!buffer.hasRemaining()) {
                        decodeByteBufferToCharacterBuffer(false);
                    }
                    if (next == '\\') {
                        request.consume();
                        next = request.nextChar();
                        if (!isQuotedSpecial(next)) {
                            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Invalid escaped character in quote: '" + next + "'");
                        }
                    }
                    // TODO: nextChar does not report accurate chars so safe to
                    // cast to byte
                    buffer.put((byte) next);
                    request.consume();
                    next = request.nextChar();
                }
                completeDecoding();
                return charBuffer.toString();

            } catch (IllegalStateException e) {
                throw new DecodingException(HumanReadableText.BAD_IO_ENCODING, "Bad character encoding", e);
            }
        }

        private void completeDecoding() throws DecodingException {
            decodeByteBufferToCharacterBuffer(true);
            flush();
            charBuffer.flip();
        }

        private void flush() throws DecodingException {
            final CoderResult coderResult = decoder.flush(charBuffer);
            if (coderResult.isOverflow()) {
                upsizeCharBuffer();
                flush();
            } else if (coderResult.isError()) {
                throw new DecodingException(HumanReadableText.BAD_IO_ENCODING, "Bad character encoding");
            }
        }

        /**
         * Decodes contents of the byte buffer to the character buffer. The
         * character buffer will be replaced by a larger one if required.
         *
         * @param endOfInput
         *            is the input ended
         */
        private CoderResult decodeByteBufferToCharacterBuffer(boolean endOfInput) throws DecodingException {
            buffer.flip();
            return decodeMoreBytesToCharacterBuffer(endOfInput);
        }

        private CoderResult decodeMoreBytesToCharacterBuffer(boolean endOfInput) throws DecodingException {
            final CoderResult coderResult = decoder.decode(buffer, charBuffer, endOfInput);
            if (coderResult.isOverflow()) {
                upsizeCharBuffer();
                return decodeMoreBytesToCharacterBuffer(endOfInput);
            } else if (coderResult.isError()) {
                throw new DecodingException(HumanReadableText.BAD_IO_ENCODING, "Bad character encoding");
            } else if (coderResult.isUnderflow()) {
                // Keep the bytes of a character not complete yet, to decode them with the next ones
                buffer.compact();
            }
            return coderResult;
        }

        /**
         * Increases the size of the character buffer.
         */
        private void upsizeCharBuffer() {
            final int oldCapacity = charBuffer.capacity();
            CharBuffer oldBuffer = charBuffer;
            charBuffer = CharBuffer.allocate(oldCapacity + QUOTED_BUFFER_INITIAL_CAPACITY);
            oldBuffer.flip();
            charBuffer.put(oldBuffer);
        }
    }

    private static final int QUOTED_BUFFER_INITIAL_CAPACITY = 64;

    public static int cap(char next) {
        return next > 'Z' ? next ^ 32 : next;
    }

    public static boolean isCHAR(char chr) {
        return (chr >= 0x01 && chr <= 0x7f);
    }

    public static boolean isListWildcard(char chr) {
        return (chr == '*' || chr == '%');
    }

    public static boolean isQuotedSpecial(char chr) {
        return (chr == '"' || chr == '\\');
    }

    private Optional<LiteralHeader> unreadLiteral = Optional.empty();
    protected char nextChar; // unknown
    protected boolean nextSeen = false;
    private boolean utf8Accept = false;
    private final StringBuilder stringBuilder = new StringBuilder();

    /**
     * Reads the next character in the current line. This method will continue
     * to return the same character until the {@link #consume()} method is
     * called.
     *
     * @return The next character TODO: character encoding is variable and
     *         cannot be determine at the token level; this char is not accurate
     *         reported; should be an octet
     * @throws DecodingException
     *             If the end-of-stream is reached.
     */
    public abstract char nextChar() throws DecodingException;

    /**
     * Reads and consumes a number of characters from the underlying reader,
     * filling the char array provided. TODO: remove unnecessary copying of
     * bits; line reader should maintain an internal ByteBuffer;
     *
     * @param size
     *            count of characters to read and consume
     * @param extraCRLF
     *            <code>true</code> if extra CRLF is wanted, <code>false</code> else
     * @throws DecodingException
     *             If a char can't be read into each array element.
     */
    public abstract Literal read(int size, boolean extraCRLF) throws IOException;

    /**
     * Sends a server command continuation request '+' back to the client,
     * requesting more data to be sent.
     */
    protected abstract void commandContinuationRequest() throws DecodingException;

    /**
     * Reads the next regular, non-space character in the current line. Spaces
     * are skipped over, but end-of-line characters will cause a
     * {@link DecodingException} to be thrown. This method will continue to
     * return the same character until the {@link #consume()} method is called.
     * 
     * @return The next non-space character.
     * @throws DecodingException
     *             If the end-of-line or end-of-stream is reached.
     */
    public char nextWordChar() throws DecodingException {
        char next = nextChar();
        while (next == ' ') {
            consume();
            next = nextChar();
        }

        if (next == '\r' || next == '\n') {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Missing argument.");
        }

        return next;
    }

    public Optional<Character> nextWordCharLenient() throws DecodingException {
        char next = nextChar();
        while (next == ' ') {
            consume();
            next = nextChar();
        }

        if (next == '\r' || next == '\n') {
            return Optional.empty();
        }

        return Optional.of(next);
    }

    /**
     * Moves the request line reader to end of the line, checking that no
     * non-space character are found.
     * 
     * @throws DecodingException
     *             If more non-space tokens are found in this line, or the
     *             end-of-file is reached.
     */
    public void eol() throws DecodingException {
        char next = nextChar();

        // Ignore trailing spaces.
        while (next == ' ') {
            consume();
            next = nextChar();
        }

        // handle DOS and unix end-of-lines
        if (next == '\r') {
            consume();
            next = nextChar();
        }

        // Check if we found extra characters.
        if (next != '\n') {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected end-of-line, found '" + (char) next + "'.");
        }
    }

    /**
     * Consumes the current character in the reader, so that subsequent calls to
     * the request will provide a new character. This method does *not* read the
     * new character, or check if such a character exists. If no current
     * character has been seen, the method moves to the next character, consumes
     * it, and moves on to the subsequent one.
     * 
     * @throws DecodingException
     *             if a the current character can't be obtained (eg we're at
     *             end-of-file).
     */
    public char consume() throws DecodingException {
        char current = nextChar();
        nextSeen = false;
        nextChar = 0;
        return current;
    }

    /**
     * Consume the rest of the line
     */
    public void consumeLine() throws DecodingException {
        char next = nextChar();
        while (next != '\n') {
            consume();
            next = nextChar();
        }
        consume();
    }

    /**
     * Reads an argument of type "atom" from the request.
     */
    public String atom() throws DecodingException {
        return consumeWord(AtomCharValidator.INSTANCE, true);
    }

    /**
     * Reads a command "tag" from the request.
     */
    public Tag tag() throws DecodingException {
        return new Tag(consumeWord(TagCharValidator.INSTANCE));
    }

    /**
     * Reads an argument of type "astring" from the request.
     */
    public String astring() throws DecodingException {
        return astring(null);
    }

    /**
     * Reads an argument of type "astring" from the request.
     */
    public String astring(Charset charset) throws DecodingException {
        char next = nextWordChar();
        switch (next) {
        case '"':
            return consumeQuoted(charset);
        case '{':
            return consumeLiteral(charset);
        default:
            return atom();
        }
    }

    /**
     * Reads an argument of type "astring" from the request, without the size limit of the string literals: the
     * caller bounds the value.
     */
    public String astringOfAnySize() throws DecodingException {
        if (nextWordChar() == '{') {
            return consumeLiteral(UTF_8, Integer.MAX_VALUE);
        }
        return astring();
    }

    /**
     * Reads an argument of type "nstring" from the request.
     */
    public String nstring() throws DecodingException {
        return nstring(MAX_STRING_LITERAL_SIZE);
    }

    private String nstring(int maxLiteralSize) throws DecodingException {
        char next = nextWordChar();
        switch (next) {
        case '"':
            return consumeQuoted();
        case '{':
            return consumeLiteral(UTF_8, maxLiteralSize);
        default:
            String value = atom();
            if ("NIL".equals(value)) {
                return null;
            } else {
                throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Invalid nstring value: valid values are '\"...\"', '{12} CRLF *CHAR8', and 'NIL'.");
            }
        }
    }

    /**
     * 
     * Reads the mailbox name via {@link #mailboxUTF7()} but also decode it via {@link ModifiedUtf7#decodeModifiedUTF7(String)}
     * 
     * If you really want to get the modified UTF7 version you should use {@link #mailboxUTF7()}
     * 
     * @return decodedMailbox
     * 
     */
    public String mailbox() throws DecodingException {
        if (utf8Accept) {
            String mailbox = astring(UTF_8);
            if (Ascii.equalsIgnoreCase(mailbox, ImapConstants.INBOX_NAME)) {
                return ImapConstants.INBOX_NAME;
            }
            return mailbox;
        }
        return decodeMailboxName(mailboxUTF7());
    }

    /**
     * Decodes a mailbox name, or a mailbox pattern, as read from the request: it is plain UTF-8 once UTF8=ACCEPT is
     * enabled, modified UTF-7 otherwise.
     */
    public String decodeMailboxName(String mailboxName) throws DecodingException {
        if (utf8Accept) {
            return mailboxName;
        }
        try {
            return ModifiedUtf7.decodeModifiedUTF7(mailboxName);
        } catch (MalformedUtf7Exception e) {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Invalid mailbox name: not a valid modified UTF-7 value", e);
        }
    }

    /**
     * When set, {@link #mailbox()} and {@link #decodeMailboxName(String)} treat
     * mailbox names as UTF-8 and do not run Modified UTF-7 decoding. Callers should set this from
     * {@code ImapSession#utf8Enabled()} once the session state is known.
     */
    public ImapRequestLineReader setUtf8Accept(boolean utf8Accept) {
        this.utf8Accept = utf8Accept;
        return this;
    }

    /**
     * Reads a "mailbox" argument from the request. Not implemented *exactly* as
     * per spec, since a quoted or literal "inbox" still yeilds "INBOX" (ie
     * still case-insensitive if quoted or literal). I think this makes sense.
     * 
     * mailbox ::= "INBOX" / astring ;; INBOX is case-insensitive. All case
     * variants of ;; INBOX (e.g. "iNbOx") MUST be interpreted as INBOX ;; not
     * as an astring.
     * 
     * Be aware that mailbox names are encoded via a modified UTF7 in unextended
     * IMAP. For more information see RFC3501. RFC9755 changes this.
     */
    public String mailboxUTF7() throws DecodingException {
        String mailbox = astring();
        if (Ascii.equalsIgnoreCase(mailbox, ImapConstants.INBOX_NAME)) {
            return ImapConstants.INBOX_NAME;
        } else {
            return mailbox;
        }
    }
    
    /**
     * Reads one <code>date</code> argument from the request.
     * 
     * @return <code>DayMonthYear</code>, not null
     */
    public DayMonthYear date() throws DecodingException {
        // RFC 3501: date = date-text / DQUOTE date-text DQUOTE
        if (nextChar() == '"') {
            consume();
            DayMonthYear date = dateText();
            if (consume() != '"') {
                throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected a closing quote after the date");
            }
            return date;
        }
        return dateText();
    }

    private DayMonthYear dateText() throws DecodingException {
        final char one = consume();
        final char two = consume();
        final int day;
        if (two == '-') {
            day = DecoderUtils.decodeFixedDay(' ', one);
        } else {
            day = DecoderUtils.decodeFixedDay(one, two);
            nextIsDash();
        }

        final char monthFirstChar = consume();
        final char monthSecondChar = consume();
        final char monthThirdChar = consume();
        final int month = DecoderUtils.decodeMonth(monthFirstChar, monthSecondChar, monthThirdChar) + 1;
        nextIsDash();
        final char milleniumChar = consume();
        final char centuryChar = consume();
        final char decadeChar = consume();
        final char yearChar = consume();
        final int year = DecoderUtils.decodeYear(milleniumChar, centuryChar, decadeChar, yearChar);
        return new DayMonthYear(day, month, year);
    }

    private void nextIsDash() throws DecodingException {
        final char next = consume();
        if (next != '-') {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected dash but was " + next);
        }
    }

    /**
     * Reads a "date-time" argument from the request.
     */
    public LocalDateTime dateTime() throws DecodingException {
        char next = nextWordChar();
        String dateString;
        if (next == '"') {
            dateString = consumeQuoted();
        } else {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "DateTime values must be quoted.");
        }

        return DecoderUtils.decodeDateTime(dateString);
    }

    /**
     * Reads the next "word from the request, comprising all characters up to
     * the next SPACE. Characters are tested by the supplied CharacterValidator,
     * and an exception is thrown if invalid characters are encountered.
     */
    public String consumeWord(CharacterValidator validator) throws DecodingException {
        return consumeWord(validator, false);
    }

    public String consumeWord(CharacterValidator validator, boolean stripParen) throws DecodingException {
        stringBuilder.setLength(0);
        char next = nextWordChar();
        while (!isWhitespace(next) && (stripParen == false || next != ')')) {
            if (validator.isValid(next)) {
                if (stripParen == false || next != '(') {
                    stringBuilder.append(next);
                }
                consume();
            } else {
                throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Invalid character: '" + next + "'");
            }
            next = nextChar();
        }
        return stringBuilder.toString();
    }

    public String readUntil(CharMatcher terminator) throws DecodingException {
        stringBuilder.setLength(0);
        char next = nextChar();
        while (!terminator.matches(next)) {
            stringBuilder.append(next);
            consume();
            next = nextChar();
        }
        return stringBuilder.toString();
    }
    
    private static boolean isWhitespace(char next) {
        return (next == ' ' || next == '\n' || next == '\r' || next == '\t');
    }

    /**
     * Reads an argument of type "literal" from the request, in the format: "{"
     * charCount "}" CRLF *CHAR8 Note before calling, the request should be
     * positioned so that nextChar is '{'. Leading whitespace is not skipped in
     * this method.
     * 
     * @param charset
     *            , or null for <code>UTF-8</code>
     */
    public String consumeLiteral(Charset charset) throws DecodingException {
        // RFC 9051/6855: literals carry UTF-8 octets once UTF8=ACCEPT is
        // enabled. Accept them unconditionally, as consumeQuoted() does:
        // UTF-8 is a superset of US-ASCII, so unextended sessions are
        // unaffected except that 8-bit octets are no longer rejected.
        return consumeLiteral(Optional.ofNullable(charset).orElse(UTF_8), MAX_STRING_LITERAL_SIZE);
    }

    private String consumeLiteral(Charset charset, int maxSize) throws DecodingException {
        try {
            ImmutablePair<Integer, Literal> literal = consumeLiteral(false, maxSize);
            // Only the stream read here is closed, not the literal: a literal may be backed by a resource shared
            // by the whole command (eg the file a large APPEND is spooled to), released by its owner once the
            // command ends.
            try (InputStream in = literal.right.getInputStream()) {
                Integer size = literal.left;
                byte[] data = IOUtils.readFully(in, size);
                ByteBuffer buffer = ByteBuffer.wrap(data);
                return decode(charset, buffer);
            } catch (IOException e) {
                throw new DecodingException(HumanReadableText.BAD_IO_ENCODING, "Bad character encoding", e);
            }
        } catch (DecodingException e) {
            throw e;
        } catch (IOException e) {
            throw new DecodingException(HumanReadableText.SOCKET_IO_FAILURE, "Could not read literal", e);
        }
    }

    /**
     * Reads the message of an APPEND or a REPLACE (RFC 4466 append-data): a literal ending the line, or, once
     * UTF8=ACCEPT is enabled, {@code UTF8 (literal8)} (RFC 6855 section 4). Leading whitespace is not skipped.
     */
    public Literal appendData() throws IOException {
        char next = nextChar();
        if (next != 'U' && next != 'u') {
            return consumeLiteral(true).right;
        }
        String keyword = atom();
        if (!UTF8_APPEND_DATA_KEYWORD.equalsIgnoreCase(keyword)) {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected a literal or UTF8 (literal8), found " + keyword);
        }
        nextWordChar();
        consumeChar('(');
        if (nextChar() == '~') {
            consume();
        }
        Literal literal = consumeLiteral(false).right;
        consumeChar(')');
        eol();
        return literal;
    }

    /**
     * @return the literal data and its expected size
     */
    public ImmutablePair<Integer, Literal> consumeLiteral(boolean extraCRLF) throws IOException {
        return consumeLiteral(extraCRLF, Integer.MAX_VALUE);
    }

    private ImmutablePair<Integer, Literal> consumeLiteral(boolean extraCRLF, int maxSize) throws IOException {
        // The 1st character must be '{'
        consumeChar('{');

        stringBuilder.setLength(0);
        char next = nextChar();
        while (next != '}' && next != '+') {
            // RFC 3501 number = 1*DIGIT: stop on anything else, without consuming it, so that a malformed announcement
            // never reads past the end of its line (and swallows the next pipelined commands)
            if (next < '0' || next > '9') {
                throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected a valid positive number as literal size");
            }
            stringBuilder.append(next);
            consume();
            next = nextChar();
        }

        // If the number is *not* suffixed with a '+', we *are* using a
        // synchronized literal, and we need to send command continuation
        // request before reading data.
        boolean synchronizedLiteral = true;
        // '+' indicates a non-synchronized literal (no command continuation
        // request)
        if (next == '+') {
            synchronizedLiteral = false;
            consumeChar('+');
        }

        // Consume the '}' and the newline
        consumeChar('}');
        consumeCRLF();

        long announcedSize = parseLiteralSize(stringBuilder.toString());
        unreadLiteral = Optional.of(new LiteralHeader(announcedSize, synchronizedLiteral, false, false));
        // Check the size before inviting the client to send the literal
        if (announcedSize > Integer.MAX_VALUE) {
            throw new DecodingException(HumanReadableText.FAILED_LITERAL_SIZE_EXCEEDED, "Literal size " + announcedSize + " is too big");
        }
        int size = (int) announcedSize;
        assertLiteralSizeAccepted(size);
        unreadLiteral = Optional.of(new LiteralHeader(announcedSize, synchronizedLiteral, false, true));
        if (size > maxSize) {
            // Refused before inviting the client to send it. A non synchronizing literal is still discarded.
            throw new DecodingException(HumanReadableText.FAILED_LITERAL_SIZE_EXCEEDED, "Literal size " + size + " is greater than the allowed size " + maxSize);
        }

        if (synchronizedLiteral) {
            commandContinuationRequest();
            unreadLiteral = Optional.of(new LiteralHeader(announcedSize, true, true, true));
        }

        Literal literal = read(size, extraCRLF);
        unreadLiteral = Optional.empty();
        return ImmutablePair.of(size, literal);
    }

    private long parseLiteralSize(String size) throws DecodingException {
        try {
            long result = Long.parseLong(size);
            if (result < 0) {
                throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected a valid positive number as literal size");
            }
            return result;
        } catch (NumberFormatException e) {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected a valid positive number as literal size");
        }
    }

    /**
     * Called before the command continuation request: throw to reject a literal size before the client sends the literal.
     */
    protected void assertLiteralSizeAccepted(int size) throws DecodingException {

    }

    /**
     * To be called by {@link #read(int, boolean)} implementations once they start consuming the literal content.
     */
    protected void literalContentConsumed() {
        unreadLiteral = Optional.empty();
    }

    /**
     * The literal whose header was read but whose content was not, if any.
     *
     * When the command is rejected, the client still sends the content of a non synchronizing literal, or of a
     * synchronizing literal it was invited to send: it is not part of the next command.
     */
    public Optional<LiteralHeader> unreadLiteral() {
        return unreadLiteral;
    }

    private String decode(Charset charset, ByteBuffer buffer) throws DecodingException {
        try {
            return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(buffer).toString();

        } catch (IllegalStateException | CharacterCodingException e) {
            throw new DecodingException(HumanReadableText.BAD_IO_ENCODING, "Bad character encoding", e);
        }
    }

    /**
     * Consumes a CRLF from the request. TODO: This is too liberal, the spec
     * insists on \r\n for new lines.
     */
    private void consumeCRLF() throws DecodingException {
        char next = nextChar();
        if (next != '\n') {
            consumeChar('\r');
        }
        consumeChar('\n');
    }

    /**
     * Consumes the next character in the request, checking that it matches the
     * expected one. This method should be used when the
     */
    public void consumeChar(char expected) throws DecodingException {
        char consumed = consume();
        if (consumed != expected) {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected:'" + expected + "' found:'" + consumed + "'");
        }
    }

    /**
     * Reads a quoted string value from the request.
     */
    public String consumeQuoted() throws DecodingException {
        return consumeQuoted(null);
    }

    /**
     * Reads a quoted string value from the request.
     */
    protected String consumeQuoted(Charset charset) throws DecodingException {
        if (charset == null) {
            return consumeQuoted(UTF_8);
        } else {
            // The 1st character must be '"'
            consumeChar('"');
            final QuotedStringDecoder decoder = new QuotedStringDecoder(charset);
            final String result = decoder.decode(this);
            consumeChar('"');
            return result;
        }
    }

    /**
     * Reads a "flags-list" argument from the request.
     */
    public Flags flagList() throws DecodingException {
        Flags flags = new Flags();
        nextWordChar();
        consumeChar('(');
        while (nextChar() != ')') {
            String nextWord = consumeWord(FlagCharValidator.INSTANCE, true);
            if (nextWord.isEmpty()) {
                // Throw to avoid an infinite loop...
                throw new DecodingException(HumanReadableText.FAILED, "Empty word encountered");
            }
            DecoderUtils.setFlag(nextWord, flags);
            nextWordChar();
        }
        consumeChar(')');

        return flags;
    }

    /**
     * Reads a "flag" argument from the request.
     */
    public Flags flag() throws DecodingException {
        Flags flags = new Flags();
        nextWordChar();

        String nextFlag = consumeWord(FlagCharValidator.INSTANCE);
        DecoderUtils.setFlag(nextFlag, flags);
        return flags;
    }

    /**
     * Calls {@link #number(boolean)} with argument of false
     * 
     * @return number
     */
    public long number() throws DecodingException {
        return number(false);
    }

    /**
     * Reads an argument of type "number" from the request
     * 
     * @param stopOnParen true if it should stop to parse on the first closing paren
     * @return number
     */
    public long number(boolean stopOnParen) throws DecodingException {
        return readDigits(stopOnParen);
    }
    
    private long readDigits(boolean stopOnParen) throws DecodingException {
        // Iterate rather than recurse: the number of digits is only bounded by the line length
        long total = 0;
        boolean first = true;
        while (true) {
            final char next;
            if (first) {
                next = nextWordChar();
            } else {
                consume();
                next = nextChar();
            }
            if (next >= '0' && next <= '9') {
                total = appendDigit(total, next);
                first = false;
                continue;
            }
            switch (next) {
            case '.':
            case ' ':
            case '>':
            case '\r':
            case '\n':
            case '\t':
                return total;
            case ')':
                if (stopOnParen && !first) {
                    return total;
                } else {
                    throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected a digit but was " + next);
                }
            default:
                throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Expected a digit but was " + next);
            }
        }
    }

    private long appendDigit(long total, char digit) throws DecodingException {
        try {
            return Math.addExact(Math.multiplyExact(total, 10), digit - '0');
        } catch (ArithmeticException e) {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Number exceeds " + Long.MAX_VALUE);
        }
    }

    /**
     * Reads an argument of type "nznumber" (a non-zero number) (NOTE this isn't
     * strictly as per the spec, since the spec disallows numbers such as "0123"
     * as nzNumbers (although it's ok as a "number". I think the spec is a bit
     * shonky.)
     */
    public long nzNumber() throws DecodingException {
        return nzNumber(false);
    }

    /**
     * Reads an argument of type "nznumber" (a non-zero number), see {@link #nzNumber()}
     *
     * @param stopOnParen true if it should stop to parse on the first closing paren
     */
    public long nzNumber(boolean stopOnParen) throws DecodingException {
        long number = number(stopOnParen);
        if (number == 0) {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Zero value not permitted.");
        }
        return number;
    }

    /**
     * Reads a "message set" argument, and parses into an IdSet.
     */
    public IdRange[] parseIdRange() throws DecodingException {
        return parseIdRange(null);
    }

    /**
     * Reads a "message set" argument, and parses into an IdSet. This also support the use of $ as sequence-set as stated in SEARCHRES RFC5182 
     */
    public IdRange[] parseIdRange(ImapSession session) throws DecodingException {
        if (session != null) {
            char c = nextWordChar();
            // Special handling for SEARCHRES extension. See RFC5182
            if (c == '$') {
                consume();
                return SearchResUtil.getSavedSequenceSet(session);
            }
        }

        // Don't fail to parse id ranges which are enclosed by "(..)"
        // See IMAP-283
        String nextWord = consumeWord(MessageSetCharValidator.INSTANCE, true);

        int commaPos = nextWord.indexOf(',');
        if (commaPos == -1) {
            return new IdRange[] { parseRange(nextWord) };
        }

        ArrayList<IdRange> rangeList = new ArrayList<>();
        int pos = 0;
        while (commaPos != -1) {
            String range = nextWord.substring(pos, commaPos);
            IdRange set = parseRange(range);
            rangeList.add(set);

            pos = commaPos + 1;
            commaPos = nextWord.indexOf(',', pos);
        }
        String range = nextWord.substring(pos);
        rangeList.add(parseRange(range));

        // merge the ranges to minimize the needed queries.
        // See IMAP-211
        List<IdRange> merged = IdRange.mergeRanges(rangeList);
        return merged.toArray(IdRange[]::new);
    }

    /**
     * Reads a sequence-set without merging its ranges: their order and boundaries are the ones given by the client, as
     * needed for the message sequence match data of QRESYNC (RFC 7162 section 3.2.5).
     */
    public IdRange[] parseIdRangeInClientOrder() throws DecodingException {
        String nextWord = consumeWord(MessageSetCharValidator.INSTANCE, true);
        String[] ranges = nextWord.split(",", -1);
        IdRange[] result = new IdRange[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            result[i] = parseRange(ranges[i]);
        }
        return result;
    }

    /**
     * Reads a UID set without merging its ranges: their order and boundaries are the ones given by the client, as
     * needed for the message sequence match data of QRESYNC (RFC 7162 section 3.2.5).
     */
    public UidRange[] parseUidRangeInClientOrder() throws DecodingException {
        String nextWord = consumeWord(MessageSetCharValidator.INSTANCE, true);
        String[] ranges = nextWord.split(",", -1);
        UidRange[] result = new UidRange[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            result[i] = parseUidRange(ranges[i]);
        }
        return result;
    }

    /**
     * Reads a "message set" argument, and parses into an IdSet. This also support the use of $ as sequence-set as stated in SEARCHRES RFC5182 
     */
    public UidRange[] parseUidRange() throws DecodingException {
        // Don't fail to parse id ranges which are enclosed by "(..)"
        // See IMAP-283
        String nextWord = consumeWord(MessageSetCharValidator.INSTANCE, true);

        int commaPos = nextWord.indexOf(',');
        if (commaPos == -1) {
            return new UidRange[] { parseUidRange(nextWord) };
        }

        ArrayList<UidRange> rangeList = new ArrayList<>();
        int pos = 0;
        while (commaPos != -1) {
            String range = nextWord.substring(pos, commaPos);
            UidRange set = parseUidRange(range);
            rangeList.add(set);

            pos = commaPos + 1;
            commaPos = nextWord.indexOf(',', pos);
        }
        String range = nextWord.substring(pos);
        rangeList.add(parseUidRange(range));

        // merge the ranges to minimize the needed queries.
        // See IMAP-211
        List<UidRange> merged = UidRange.mergeRanges(rangeList);
        return merged.toArray(UidRange[]::new);
    }

    public PartialRange parsePartialRange() throws DecodingException {
        String nextWord = consumeWord(PartialRangeCharValidator.INSTANCE, true);

        if (!nextWord.contains(":")) {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "PartialRange should contain ':'");
        }

        String lowValString = nextWord.substring(0, nextWord.indexOf(':'));
        String upValString = nextWord.substring(nextWord.indexOf(':') + 1);

        try {
            return new PartialRange(Long.parseLong(lowValString),
                Long.parseLong(upValString));
        } catch (NumberFormatException e) {
            throw new DecodingException(HumanReadableText.ILLEGAL_ARGUMENTS, "Invalid partial range " + nextWord, e);
        }
    }
    
    /**
     * Reads the first non-space character in the current line. This method will continue
     * to resume if meet space character until meet the non-space character.
     *
     * @return The next first non-space character
     * @throws DecodingException
     *             If the end-of-stream is reached.
     */
    public char nextNonSpaceChar() throws DecodingException {
        char next = nextChar();
        while (next == ' ') {
            consume();
            next = nextChar();
        }
        return next;
    }
    
    /**
     * Parse a range which use a ":" as delimiter
     *
     * @return idRange
     */
    private IdRange parseRange(String range) throws DecodingException {
        int pos = range.indexOf(':');
        try {
            if (pos == -1) {

                // Check if its a single "*" and so should return last message
                // in mailbox. See IMAP-289
                if (range.length() == 1 && range.charAt(0) == '*') {
                    return new IdRange(Long.MAX_VALUE, Long.MAX_VALUE);
                } else {
                    long value = parseUnsignedInteger(range);
                    return new IdRange(value);
                }
            } else {
                // Make sure we detect the low and high value
                // See https://issues.apache.org/jira/browse/IMAP-212
                long val1 = parseUnsignedInteger(range.substring(0, pos));
                long val2 = parseUnsignedInteger(range.substring(pos + 1));

                // handle "*:*" ranges. See IMAP-289
                if (val1 == Long.MAX_VALUE && val2 == Long.MAX_VALUE) {
                    return new IdRange(Long.MAX_VALUE, Long.MAX_VALUE);
                } else if (val1 <= val2) {
                    return new IdRange(val1, val2);
                } else if (val1 == Long.MAX_VALUE) {
                    // *:<num> message range must be converted to <num>:*
                    // See IMAP-290
                    return new IdRange(val2, Long.MAX_VALUE);
                } else {
                    return new IdRange(val2, val1);
                }
            }
        } catch (NumberFormatException e) {
            throw new DecodingException(HumanReadableText.INVALID_MESSAGESET, "Invalid message set.", e);
        }
    }

    /**
     * Parse a range which use a ":" as delimiter
     */
    private UidRange parseUidRange(String range) throws DecodingException {
        int pos = range.indexOf(':');
        try {
            if (pos == -1) {

                // Check if its a single "*" and so should return last message
                // in mailbox. See IMAP-289
                if (range.length() == 1 && range.charAt(0) == '*') {
                    return new UidRange(MessageUid.MAX_VALUE);
                } else {
                    long value = parseUnsignedInteger(range);
                    return new UidRange(MessageUid.of(value));
                }
            } else {
                // Make sure we detect the low and high value
                // See https://issues.apache.org/jira/browse/IMAP-212
                long val1 = parseUnsignedInteger(range.substring(0, pos));
                long val2 = parseUnsignedInteger(range.substring(pos + 1));

                // handle "*:*" ranges. See IMAP-289
                if (val1 == Long.MAX_VALUE && val2 == Long.MAX_VALUE) {
                    return new UidRange(MessageUid.MAX_VALUE);
                } else if (val1 <= val2) {
                    return new UidRange(MessageUid.of(val1), MessageUid.of(val2));
                } else if (val1 == Long.MAX_VALUE) {
                    // *:<num> message range must be converted to <num>:*
                    // See IMAP-290
                    return new UidRange(MessageUid.of(val2), MessageUid.MAX_VALUE);
                } else {
                    return new UidRange(MessageUid.of(val2), MessageUid.of(val1));
                }
            }
        } catch (NumberFormatException e) {
            throw new DecodingException(HumanReadableText.INVALID_MESSAGESET, "Invalid message set.", e);
        }
    }
    
    private long parseUnsignedInteger(String value) throws DecodingException {
        if (value.length() == 1 && value.charAt(0) == '*') {
            return Long.MAX_VALUE;
        } else {
            long number = Long.parseLong(value);
            if (number < ImapConstants.MIN_NZ_NUMBER || number > ImapConstants.MAX_NZ_NUMBER) {
                throw new DecodingException(HumanReadableText.INVALID_MESSAGESET, "Invalid message set. Numbers must be unsigned 32-bit Integers");
            }
            return number;

        }
    }

}
