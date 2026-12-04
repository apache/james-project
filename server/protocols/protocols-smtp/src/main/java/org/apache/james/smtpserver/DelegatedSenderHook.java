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

package org.apache.james.smtpserver;

import java.util.List;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.mailbox.DelegatedSendAs;
import org.apache.james.protocols.api.ProtocolSession;
import org.apache.james.protocols.smtp.SMTPRetCode;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.core.esmtp.AuthCmdHandler;
import org.apache.james.protocols.smtp.dsn.DSNStatus;
import org.apache.james.protocols.smtp.hook.HookResult;
import org.apache.james.protocols.smtp.hook.HookReturnCode;
import org.apache.james.server.core.AddressFields;
import org.apache.james.user.api.UsersRepository;
import org.apache.james.user.api.UsersRepositoryException;
import org.apache.mailet.Mail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Upon delegation (SASL authorization identity), a delegatee restricted to sending on behalf of the delegator (see
 * {@link DelegatedSendAs}) discloses itself in the <code>Sender</code> header field (RFC 5322 section 3.6.2).
 *
 * <p>Mail clients being unaware of this restriction, a missing <code>Sender</code> field is added, naming the
 * delegatee. A <code>Sender</code> field naming someone else is refused.</p>
 *
 * <pre>
 * &lt;handler class="org.apache.james.smtpserver.DelegatedSenderHook"/&gt;
 * </pre>
 */
public class DelegatedSenderHook implements JamesMessageHook {
    private static final Logger LOGGER = LoggerFactory.getLogger(DelegatedSenderHook.class);
    private static final String SENDER = "Sender";
    private static final HookResult SENDER_MISMATCH = HookResult.builder()
        .hookReturnCode(HookReturnCode.deny())
        .smtpReturnCode(SMTPRetCode.MAILBOX_PERM_UNAVAILABLE)
        .smtpDescription(DSNStatus.getStatus(DSNStatus.PERMANENT, DSNStatus.SECURITY_AUTH)
            + " This delegation requires the Sender header to name the authenticated user")
        .build();
    private static final HookResult SEVERAL_SENDER_FIELDS = HookResult.builder()
        .hookReturnCode(HookReturnCode.deny())
        .smtpReturnCode(SMTPRetCode.MAILBOX_PERM_UNAVAILABLE)
        .smtpDescription(DSNStatus.getStatus(DSNStatus.PERMANENT, DSNStatus.SECURITY_AUTH)
            + " This delegation requires a single Sender header naming the authenticated user")
        .build();
    private static final HookResult TEMPORARY_FAILURE = HookResult.builder()
        .hookReturnCode(HookReturnCode.denySoft())
        .smtpReturnCode(SMTPRetCode.LOCAL_ERROR)
        .smtpDescription(DSNStatus.getStatus(DSNStatus.TRANSIENT, DSNStatus.SYSTEM_OTHER)
            + " Temporary error while checking the delegation")
        .build();

    private final DelegatedSendAs delegatedSendAs;
    private final UsersRepository usersRepository;

    @Inject
    public DelegatedSenderHook(DelegatedSendAs delegatedSendAs, UsersRepository usersRepository) {
        this.delegatedSendAs = delegatedSendAs;
        this.usersRepository = usersRepository;
    }

    @Override
    public HookResult onMessage(SMTPSession session, Mail mail) {
        Username delegator = session.getUsername();
        if (delegator == null) {
            return HookResult.DECLINED;
        }
        Optional<Username> delegatee = session.getAttachment(AuthCmdHandler.AUTHENTICATED_USER, ProtocolSession.State.Connection)
            .filter(authenticatedUser -> !authenticatedUser.equals(delegator));
        if (delegatee.isEmpty()) {
            return HookResult.DECLINED;
        }
        try {
            if (Boolean.TRUE.equals(delegatedSendAs.canSendAs(delegator, delegatee.get()).block())) {
                return HookResult.DECLINED;
            }
            return discloseDelegatee(mail, delegatee.get());
        } catch (Exception e) {
            LOGGER.error("Could not check whether {} may send as {}", delegatee.get().asString(), delegator.asString(), e);
            return TEMPORARY_FAILURE;
        }
    }

    private HookResult discloseDelegatee(Mail mail, Username delegatee) throws MessagingException, UsersRepositoryException {
        String[] senderFields = Optional.ofNullable(mail.getMessage().getHeader(SENDER)).orElse(new String[0]);
        // A blank Sender field stands for a missing one
        if (senderFields.length == 0 || (senderFields.length == 1 && senderFields[0].isBlank())) {
            // Upon virtual hosting being disabled, the username is not a mail address
            mail.getMessage().setHeader(SENDER, usersRepository.getMailAddressFor(delegatee).asString());
            return HookResult.DECLINED;
        }
        // Mail readers do not agree on which of several Sender fields to show (RFC 5322 allows one)
        if (senderFields.length > 1) {
            LOGGER.warn("{} restricted to sending on behalf of {} tried to send a mail with {} Sender headers",
                delegatee.asString(), mail.getMaybeSender().asString(), senderFields.length);
            return SEVERAL_SENDER_FIELDS;
        }
        String senderField = senderFields[0];
        if (namesOnly(senderField, delegatee)) {
            return HookResult.DECLINED;
        }
        LOGGER.warn("{} restricted to sending on behalf of {} tried to send a mail with Sender header {}",
            delegatee.asString(), mail.getMaybeSender().asString(), senderField);
        return SENDER_MISMATCH;
    }

    private boolean namesOnly(String senderField, Username delegatee) {
        try {
            List<InternetAddress> senders = AddressFields.parse(senderField);
            return !senders.isEmpty() && senders.stream()
                .allMatch(sender -> isDelegatee(sender, delegatee));
        } catch (AddressException e) {
            return false;
        }
    }

    private boolean isDelegatee(InternetAddress sender, Username delegatee) {
        try {
            return usersRepository.getUsername(new MailAddress(sender.getAddress())).equals(delegatee);
        } catch (AddressException | IllegalArgumentException | UsersRepositoryException e) {
            return false;
        }
    }
}
