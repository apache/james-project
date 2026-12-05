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
package org.apache.james.lmtpserver;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import jakarta.mail.internet.MimeMessage;

import org.apache.james.core.MailAddress;
import org.apache.james.protocols.api.ProtocolSession;
import org.apache.james.protocols.api.Response;
import org.apache.james.protocols.api.handler.WiringException;
import org.apache.james.protocols.lmtp.LMTPMultiResponse;
import org.apache.james.protocols.lmtp.hook.DeliverToRecipientHook;
import org.apache.james.protocols.smtp.SMTPResponse;
import org.apache.james.protocols.smtp.SMTPRetCode;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.core.AbstractHookableCmdHandler;
import org.apache.james.protocols.smtp.dsn.DSNStatus;
import org.apache.james.server.core.MimeMessageInputStreamSource;
import org.apache.james.smtpserver.DataLineJamesMessageHookHandler;
import org.apache.james.smtpserver.JamesMessageHook;
import org.apache.mailet.Mail;

import com.github.fge.lambdas.Throwing;
import com.google.common.collect.ImmutableList;

/**
 * Handler which takes care of deliver the mail to the recipients INBOX
 */
public class DataLineLMTPHandler extends DataLineJamesMessageHookHandler {

    private final List<DeliverToRecipientHook> handlers = new ArrayList<>();


    @Override
    protected Response processExtensions(SMTPSession session, Mail mail, MimeMessageInputStreamSource mmiss) {
        List<MailAddress> acceptedRecipients = acceptedRecipients(session);
        try {
            SMTPResponse hookResponse = executeMessageHooks(session, mail, mmiss);
            if (hookResponse != null) {
                return replyPerAcceptedRecipient(acceptedRecipients, recipient -> hookResponse);
            }

            // build a wrapper around the Mail
            ReadOnlyMailEnvelope env = new ReadOnlyMailEnvelope(mail);
            Map<MailAddress, Response> responses = new HashMap<>();
            return replyPerAcceptedRecipient(acceptedRecipients,
                recipient -> responses.computeIfAbsent(recipient, any -> deliver(session, recipient, env)));
        } finally {
            session.resetState();
        }
    }

    @Override
    protected Response transactionFailed(SMTPSession session, SMTPResponse response) {
        return replyPerAcceptedRecipient(acceptedRecipients(session), recipient -> response);
    }

    /**
     * The successful RCPT commands, in their order, a repeated recipient included. To be read before any processing:
     * LMTP replies, and the deliveries of this handler and of the split execution of {@link MailetContainerHandler},
     * follow this list. Recipient changes made by JamesMessageHooks do not change them.
     */
    static List<MailAddress> acceptedRecipients(SMTPSession session) {
        return session.getAttachment(SMTPSession.RCPT_LIST, ProtocolSession.State.Transaction)
            .map(ImmutableList::copyOf)
            .orElse(ImmutableList.of());
    }

    /**
     * RFC 2033 section 4.2: one reply per successful RCPT command, in their order, even when a recipient is repeated.
     * The mail holds each recipient once.
     */
    static Response replyPerAcceptedRecipient(List<MailAddress> acceptedRecipients, Function<MailAddress, Response> responseOf) {
        if (acceptedRecipients.isEmpty()) {
            // DATA is only accepted after a successful RCPT
            return new SMTPResponse(SMTPRetCode.BAD_SEQUENCE, DSNStatus.getStatus(DSNStatus.PERMANENT, DSNStatus.DELIVERY_OTHER) + " No recipients");
        }
        return LMTPMultiResponse.of(acceptedRecipients.stream()
            .map(responseOf)
            .collect(ImmutableList.toImmutableList()));
    }

    private Response deliver(SMTPSession session, MailAddress recipient, ReadOnlyMailEnvelope env) {
        for (DeliverToRecipientHook handler : handlers) {
            Response response = AbstractHookableCmdHandler.calcDefaultSMTPResponse(handler.deliver(session, recipient, env));
            if (response != null) {
                return response;
            }
        }
        // Add some default response for not handled responses
        return new SMTPResponse(SMTPRetCode.LOCAL_ERROR, DSNStatus.getStatus(DSNStatus.TRANSIENT, DSNStatus.UNDEFINED_STATUS) + "Temporary error deliver message to " + recipient);
    }

    @Override
    public List<Class<?>> getMarkerInterfaces() {
        List<Class<?>> markers = new ArrayList<>(super.getMarkerInterfaces());
        markers.add(DeliverToRecipientHook.class);
        return markers;
    }

    @SuppressWarnings("unchecked")
    @Override
    public void wireExtensions(Class<?> interfaceName, List<?> extension) throws WiringException {
        if (interfaceName.equals(DeliverToRecipientHook.class)) {
            handlers.addAll((Collection<? extends DeliverToRecipientHook>) extension);
        } else if (!interfaceName.equals(JamesMessageHook.class) || !extension.isEmpty()) {
            // Delivery is done by the DeliverToRecipientHooks: JamesMessageHooks are optional here
            super.wireExtensions(interfaceName, extension);
        }
    }

    public static final class ReadOnlyMailEnvelope extends MailToMailEnvelopeWrapper {
        private final String mailId;
        private final Optional<String> mimeMessageId;

        public ReadOnlyMailEnvelope(Mail mail) {
            super(mail, null);
            this.mailId = mail.getName();
            this.mimeMessageId = Optional.ofNullable(Throwing.supplier(mail::getMessage).get())
                .map(Throwing.function(MimeMessage::getMessageID));
        }

        @Override
        public OutputStream getMessageOutputStream() throws IOException {
            throw new IOException("Read-only envelope");
        }

        public String getMailId() {
            return mailId;
        }

        public Optional<String> getMimeMessageId() {
            return mimeMessageId;
        }
    }
}
