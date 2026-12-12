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

import java.util.Collection;
import java.util.List;
import java.util.stream.Stream;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;

import org.apache.james.core.MailAddress;
import org.apache.james.util.lambdas.Throwing;
import org.apache.mailet.Attribute;
import org.apache.mailet.AttributeName;
import org.apache.mailet.AttributeUtils;
import org.apache.mailet.AttributeValue;
import org.apache.mailet.Mail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;

/**
 * Utility methods helpful for actions.
 */
public class ActionUtils {
    private static final Logger LOGGER = LoggerFactory.getLogger(ActionUtils.class);

    private static final String ATTRIBUTE_PREFIX = ActionUtils.class.getPackage().getName() + ".";
    public static final AttributeName REDIRECT_HISTORY = AttributeName.of(ATTRIBUTE_PREFIX + "redirectHistory");
    public static final int MAX_REDIRECT_HOPS = 10;

    /**
     * Detect and handle locally looping mail. External loop detection is left
     * to the MTA.
     */
    public static void detectAndHandleLocalLooping(Mail aMail, ActionContext context, String anAttributeSuffix) {
        MailAddress thisRecipient = context.getRecipient();
        AttributeName attributeName = AttributeName.of(ATTRIBUTE_PREFIX + anAttributeSuffix);
        AttributeUtils
            .getValueAndCastFromMail(aMail, attributeName, String.class)
            .filter(Throwing.predicate(lastRecipient -> new MailAddress(lastRecipient).equals(thisRecipient)))
            .ifPresent(Throwing.consumer(any -> {
                MessagingException ex = new MessagingException(
                        "This message is looping! Message ID: "
                                + aMail.getMessage().getMessageID());
                LOGGER.warn(ex.getMessage(), ex);
                throw ex;
            }).sneakyThrow());
        aMail.setAttribute(new Attribute(attributeName, AttributeValue.of(thisRecipient.asString())));
    }

    /**
     * The redirected copy of a mail is a new mail that goes through the mail processing again: it carries the addresses
     * it was already redirected from, so that a redirection back to one of them, or a too long chain of redirections,
     * is refused.
     *
     * @return the history to set on the redirected copy
     */
    public static Attribute redirectHistory(Mail aMail, ActionContext context, MailAddress target) throws MessagingException {
        MailAddress thisRecipient = context.getRecipient();
        List<MailAddress> history = aMail.getAttribute(REDIRECT_HISTORY)
            .map(attribute -> attribute.getValue().getValue())
            .filter(Collection.class::isInstance)
            .stream()
            .flatMap(values -> ((Collection<?>) values).stream())
            .filter(AttributeValue.class::isInstance)
            .map(value -> ((AttributeValue<?>) value).getValue())
            .filter(String.class::isInstance)
            .flatMap(address -> parse((String) address))
            .collect(ImmutableList.toImmutableList());

        if (history.size() >= MAX_REDIRECT_HOPS || history.contains(thisRecipient) || history.contains(target)) {
            MessagingException ex = new MessagingException("This message is looping! It was already redirected from "
                + history + ", not redirecting it from " + thisRecipient + " to " + target
                + ". Message ID: " + aMail.getMessage().getMessageID());
            LOGGER.warn(ex.getMessage());
            throw ex;
        }

        return new Attribute(REDIRECT_HISTORY, AttributeValue.of(ImmutableList.<AttributeValue<?>>builder()
            .addAll(history.stream().map(address -> AttributeValue.of(address.asString())).toList())
            .add(AttributeValue.of(thisRecipient.asString()))
            .build()));
    }

    private static Stream<MailAddress> parse(String address) {
        try {
            return Stream.of(new MailAddress(address));
        } catch (AddressException e) {
            return Stream.empty();
        }
    }
}
