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

package org.apache.james.smtpserver.dsn;

import static org.apache.james.protocols.api.ProtocolSession.State.Transaction;
import static org.apache.mailet.DsnParameters.NOTIFY_PARAMETER;
import static org.apache.mailet.DsnParameters.ORCPT_PARAMETER;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.james.core.MailAddress;
import org.apache.james.core.MaybeSender;
import org.apache.james.protocols.api.ProtocolSession;
import org.apache.james.protocols.smtp.SMTPRetCode;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.dsn.DSNStatus;
import org.apache.james.protocols.smtp.hook.HookResult;
import org.apache.james.protocols.smtp.hook.HookReturnCode;
import org.apache.james.protocols.smtp.hook.RcptHook;
import org.apache.mailet.DsnParameters;
import org.apache.mailet.DsnParameters.RecipientDsnParameters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

public class DSNRcptParameterHook implements RcptHook {
    private static final Logger LOGGER = LoggerFactory.getLogger(DSNRcptParameterHook.class);

    /**
     * The parameters of the last RCPT command are pending, as a later hook can still refuse it: they are only retained
     * once its recipient was added to the recipients of the mail.
     */
    public static class Builder {
        private record Pending(MailAddress recipient, RecipientDsnParameters parameters, int position) {
            private boolean isAccepted(List<MailAddress> recipients) {
                return recipients.size() > position && recipients.get(position).equals(recipient);
            }
        }

        private final Map<MailAddress, RecipientDsnParameters> entries;
        private Optional<Pending> pending;

        public Builder() {
            entries = new LinkedHashMap<>();
            pending = Optional.empty();
        }

        private void add(MailAddress recipient, RecipientDsnParameters parameters, List<MailAddress> acceptedRecipients) {
            pending = Optional.of(new Pending(recipient, parameters, acceptedRecipients.size()));
        }

        private Builder settle(List<MailAddress> acceptedRecipients) {
            pending.filter(last -> last.isAccepted(acceptedRecipients))
                .ifPresent(last -> entries.put(last.recipient(), last.parameters()));
            pending = Optional.empty();
            return this;
        }

        private ImmutableMap<MailAddress, RecipientDsnParameters> build() {
            return ImmutableMap.copyOf(entries);
        }
    }

    public static final ProtocolSession.AttachmentKey<Builder> DSN_RCPT_PARAMETERS =
        ProtocolSession.AttachmentKey.of("DSN_RCPT_PARAMETERS", Builder.class);

    public static ImmutableMap<MailAddress, RecipientDsnParameters> parametersOfAcceptedRecipients(SMTPSession session) {
        return session.getAttachment(DSN_RCPT_PARAMETERS, Transaction)
            .map(builder -> builder.settle(acceptedRecipients(session)).build())
            .orElse(ImmutableMap.of());
    }

    private static List<MailAddress> acceptedRecipients(SMTPSession session) {
        return session.getAttachment(SMTPSession.RCPT_LIST, Transaction)
            .orElse(ImmutableList.of());
    }

    private static HookResult syntaxError(String description) {
        return HookResult.builder()
            .hookReturnCode(HookReturnCode.deny())
            .smtpReturnCode(SMTPRetCode.SYNTAX_ERROR_ARGUMENTS)
            .smtpDescription(DSNStatus.getStatus(DSNStatus.PERMANENT, DSNStatus.DELIVERY_INVALID_ARG) + " " + description)
            .build();
    }

    @Override
    public Set<String> supportedParameters() {
        return ImmutableSet.of(ORCPT_PARAMETER, NOTIFY_PARAMETER);
    }

    @Override
    public HookResult doRcpt(SMTPSession session, MaybeSender sender, MailAddress rcpt, Map<String, String> parameters) {
        List<MailAddress> acceptedRecipients = acceptedRecipients(session);
        Builder builder = session.getAttachment(DSN_RCPT_PARAMETERS, Transaction)
            .orElseGet(Builder::new)
            .settle(acceptedRecipients);
        try {
            DsnParameters.RecipientDsnParameters.fromSMTPArgLine(parameters)
                .ifPresent(rcptParameters -> {
                    builder.add(rcpt, rcptParameters, acceptedRecipients);
                    session.setAttachment(DSN_RCPT_PARAMETERS, builder, Transaction);
                });
            return HookResult.DECLINED;
        } catch (IllegalArgumentException e) {
            LOGGER.debug("Invalid DSN RCPT parameters {} for <{}>", parameters, rcpt.asString(), e);
            return syntaxError("Invalid NOTIFY or ORCPT parameter value");
        }
    }
}
