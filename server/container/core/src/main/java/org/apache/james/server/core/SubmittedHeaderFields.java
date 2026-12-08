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

package org.apache.james.server.core;

import java.io.IOException;
import java.util.Collections;
import java.util.Optional;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;

/**
 * Checks done on messages submitted by authenticated users, before their sender fields are checked.
 *
 * Mail readers and the checks may otherwise read different From or Sender fields: Jakarta Mail joins several From
 * fields and returns the first Sender field only.
 */
public class SubmittedHeaderFields {
    public enum Violation {
        SEVERAL_FROM("More than one From field"),
        SEVERAL_SENDER("More than one Sender field"),
        INVALID_FIELD_NAME("Invalid header field name"),
        BARE_CARRIAGE_RETURN("Bare CR in the header block");

        private final String description;

        Violation(String description) {
            this.description = description;
        }

        public String description() {
            return description;
        }
    }

    /**
     * @return why the message is refused, if it is
     */
    public static Optional<Violation> violation(MimeMessage message) throws MessagingException {
        // Jakarta Mail ends a header line at a bare CR while mime4j does not: the fields checked below could differ
        // from the ones shown to recipients, or even be hidden when the bare CRs make Jakarta Mail read an empty line
        if (holdsABareCarriageReturn(message)) {
            return Optional.of(Violation.BARE_CARRIAGE_RETURN);
        }
        if (count(message, "From") > 1) {
            return Optional.of(Violation.SEVERAL_FROM);
        }
        if (count(message, "Sender") > 1) {
            return Optional.of(Violation.SEVERAL_SENDER);
        }
        for (String line : Collections.list(message.getAllHeaderLines())) {
            if (!hasValidName(line)) {
                return Optional.of(Violation.INVALID_FIELD_NAME);
            }
        }
        return Optional.empty();
    }

    private static boolean holdsABareCarriageReturn(MimeMessage message) throws MessagingException {
        try {
            return MimeMessageUtil.headerBlockHoldsABareCarriageReturn(message);
        } catch (IOException e) {
            throw new MessagingException("Unable to read the header block", e);
        }
    }

    private static int count(MimeMessage message, String name) throws MessagingException {
        return Optional.ofNullable(message.getHeader(name))
            .map(values -> values.length)
            .orElse(0);
    }

    // RFC 5322 section 3.6.8: field-name = 1*ftext, immediately followed by ':'.
    private static boolean hasValidName(String line) {
        int colon = line.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        for (int i = 0; i < colon; i++) {
            char c = line.charAt(i);
            if (c < 33 || c > 126) {
                return false;
            }
        }
        return true;
    }
}
