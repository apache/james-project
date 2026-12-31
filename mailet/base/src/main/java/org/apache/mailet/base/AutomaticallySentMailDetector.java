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

package org.apache.mailet.base;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

import org.apache.james.mime4j.stream.ParserCursor;
import org.apache.james.mime4j.stream.RawFieldParser;
import org.apache.james.mime4j.util.ByteSequence;
import org.apache.james.mime4j.util.ContentUtil;
import org.apache.mailet.Mail;

import com.google.common.base.CharMatcher;

public interface AutomaticallySentMailDetector {

    String AUTO_SUBMITTED_HEADER = "Auto-Submitted";
    String AUTO_REPLIED_VALUE = "auto-replied";
    String AUTO_GENERATED_VALUE = "auto-generated";
    String AUTO_NOTIFIED_VALUE = "auto-notified";
    String NOT_AUTO_SUBMITTED_VALUE = "no";

    /**
     * @return true when an Auto-Submitted header holds any keyword but <code>no</code> (RFC-3834 section 5)
     */
    static boolean isAutoSubmitted(MimeMessage message) throws MessagingException {
        return hasAutoSubmittedKeyword(message, keyword -> !keyword.isEmpty() && !keyword.equals(NOT_AUTO_SUBMITTED_VALUE));
    }

    /**
     * @return true when an Auto-Submitted header holds the <code>auto-replied</code> keyword: unlike
     * {@link #isAutoSubmitted(MimeMessage)}, false for the notifications
     */
    static boolean isAutoReplied(MimeMessage message) throws MessagingException {
        return hasAutoSubmittedKeyword(message, AUTO_REPLIED_VALUE::equals);
    }

    private static boolean hasAutoSubmittedKeyword(MimeMessage message, Predicate<String> predicate) throws MessagingException {
        return Optional.ofNullable(message.getHeader(AUTO_SUBMITTED_HEADER))
            .stream()
            .flatMap(Arrays::stream)
            .map(AutomaticallySentMailDetector::autoSubmittedKeyword)
            .anyMatch(predicate);
    }

    /**
     * The keyword is case-insensitive, and comes with optional comments and parameters
     */
    private static String autoSubmittedKeyword(String headerValue) {
        ByteSequence value = ContentUtil.encode(headerValue);
        BitSet parametersDelimiter = RawFieldParser.INIT_BITSET(';');
        String token = RawFieldParser.DEFAULT.parseToken(value, new ParserCursor(0, value.length()), parametersDelimiter);
        int end = CharMatcher.whitespace().indexIn(token);
        return (end < 0 ? token : token.substring(0, end)).toLowerCase(Locale.US);
    }

    boolean isAutomaticallySent(Mail mail) throws MessagingException;

    boolean isMailingList(Mail mail) throws MessagingException;

    boolean isAutoSubmitted(Mail mail) throws MessagingException;

    boolean isMdnSentAutomatically(Mail mail) throws MessagingException;
}
