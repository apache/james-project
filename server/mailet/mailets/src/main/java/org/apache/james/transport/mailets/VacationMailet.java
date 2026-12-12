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

package org.apache.james.transport.mailets;

import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

import jakarta.inject.Inject;
import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import org.apache.james.core.MailAddress;
import org.apache.james.mime4j.dom.address.Mailbox;
import org.apache.james.mime4j.field.address.LenientAddressParser;
import org.apache.james.transport.util.MimeMessageBodyGenerator;
import org.apache.james.util.StreamUtils;
import org.apache.james.util.date.ZonedDateTimeProvider;
import org.apache.james.util.lambdas.Throwing;
import org.apache.james.vacation.api.AccountId;
import org.apache.james.vacation.api.RecipientId;
import org.apache.james.vacation.api.Vacation;
import org.apache.james.vacation.api.VacationService;
import org.apache.mailet.Mail;
import org.apache.mailet.base.AutomaticallySentMailDetector;
import org.apache.mailet.base.GenericMailet;
import org.apache.mailet.base.MailetUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class VacationMailet extends GenericMailet {

    enum ReplyMode {
        ENVELOPE("envelope"),
        REPLY_TO_HEADER("replyToHeader");

        public static Optional<ReplyMode> parse(String value) {
            return Arrays.stream(ReplyMode.values())
                .filter(replyMode -> replyMode.value.equalsIgnoreCase(value))
                .findFirst();
        }

        private final String value;

        ReplyMode(String value) {
            this.value = value;
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(VacationMailet.class);

    private final VacationService vacationService;
    private final ZonedDateTimeProvider zonedDateTimeProvider;
    private final AutomaticallySentMailDetector automaticallySentMailDetector;
    private final MimeMessageBodyGenerator mimeMessageBodyGenerator;
    private boolean useUserAsMailFrom = false;
    private ReplyMode replyMode = ReplyMode.REPLY_TO_HEADER;

    @Inject
    public VacationMailet(VacationService vacationService, ZonedDateTimeProvider zonedDateTimeProvider,
                          AutomaticallySentMailDetector automaticallySentMailDetector,
                          MimeMessageBodyGenerator mimeMessageBodyGenerator) {
        this.vacationService = vacationService;
        this.zonedDateTimeProvider = zonedDateTimeProvider;
        this.automaticallySentMailDetector = automaticallySentMailDetector;
        this.mimeMessageBodyGenerator = mimeMessageBodyGenerator;
    }

    @Override
    public void service(Mail mail) {
        try {
            if (!mail.hasSender()) {
                return;
            }
            boolean hasReplyToHeaderField = Optional.ofNullable(getReplyTo(mail))
                .map(replyToFields -> replyToFields.length > 0)
                .orElse(false);
            if (!automaticallySentMailDetector.isAutomaticallySent(mail) && hasReplyToHeaderField && !isNoReplySender(mail)) {
                ZonedDateTime processingDate = zonedDateTimeProvider.get();
                mail.getRecipients()
                    .forEach(Throwing.consumer(mailAddress -> manageVacation(mailAddress, mail, processingDate)));
            }
        } catch (AddressException e) {
            if (!e.getMessage().equals("Empty address")) {
                LOGGER.warn("Can not process vacation for one or more recipients in {}", mail.getRecipients(), e);
            }
        } catch (Exception e) {
            LOGGER.warn("Can not process vacation for one or more recipients in {}", mail.getRecipients(), e);
        }
    }

    @Override
    public void init() throws MessagingException {
        useUserAsMailFrom = MailetUtil.getInitParameter(getMailetConfig(), "useUserAsMailFrom").orElse(false);
        replyMode = Optional.ofNullable(getInitParameter("replyMode"))
            .map(value -> ReplyMode.parse(value).orElseThrow(() -> new IllegalArgumentException("Unsupported ReplyMode " + value)))
            .orElse(ReplyMode.REPLY_TO_HEADER);
    }

    private static Address[] getReplyTo(Mail mail) throws MessagingException {
        try {
            return mail.getMessage().getReplyTo();
        } catch (AddressException e) {
            InternetAddress[] replyTo = parseReplyToField(mail)
                .map(Throwing.function(InternetAddress::new))
                .toArray(InternetAddress[]::new);

            if (replyTo.length > 0) {
                LOGGER.info("Recovering from badly formatted Reply-To. Original value {}, deduced value {}",
                    ImmutableList.copyOf(mail.getMessage().getHeader("Reply-To")), ImmutableList.copyOf(replyTo), e);
                mail.getMessage().setReplyTo(replyTo);
                return replyTo;
            } else {
                throw e;
            }
        }
    }

    private static Stream<String> parseReplyToField(Mail mail) throws MessagingException {
        return StreamUtils.ofNullable(mail.getMessage().getHeader("Reply-To"))
            .map(LenientAddressParser.DEFAULT::parseAddressList)
            .flatMap(Collection::stream)
            .filter(Mailbox.class::isInstance)
            .map(Mailbox.class::cast)
            .map(Mailbox::getAddress);
    }

    private void manageVacation(MailAddress recipient, Mail processedMail, ZonedDateTime processingDate) throws MessagingException {
        if (isSentToSelf(processedMail.getMaybeSender().asOptional(), recipient)) {
            return;
        }

        RecipientId replyRecipient = computeReplyRecipient(processedMail);
        VacationInformation vacationInformation = retrieveVacationInformation(recipient, replyRecipient);

        boolean shouldSendNotification = vacationInformation.vacation().isActiveAtDate(processingDate) && !vacationInformation.alreadySent;
        if (shouldSendNotification) {
            sendNotification(processedMail, vacationInformation);
        }
    }

    private RecipientId computeReplyRecipient(Mail processedMail) throws MessagingException {
        return switch (replyMode) {
            case ENVELOPE -> RecipientId.fromMailAddress(processedMail.getMaybeSender().get());
            case REPLY_TO_HEADER -> RecipientId.fromMailAddress(
                parseReplyToField(processedMail)
                    .findFirst()
                    .map(Throwing.function(MailAddress::new))
                    .orElse(processedMail.getMaybeSender().get()));
        };
    }

    record VacationInformation(Vacation vacation, MailAddress recipient, AccountId accountId, RecipientId replyRecipient, Boolean alreadySent) {

    }

    private VacationInformation retrieveVacationInformation(MailAddress recipient, RecipientId replyRecipient) {
        AccountId accountId = AccountId.fromString(recipient.toString());
        Mono<Vacation> vacation = vacationService.retrieveVacation(accountId);
        Mono<Boolean> alreadySent = vacationService.isNotificationRegistered(accountId, replyRecipient);
        return Flux.combineLatest(vacation, alreadySent, (a, b) -> new VacationInformation(a, recipient, accountId, replyRecipient, b)).blockFirst();
    }

    private boolean isNoReplySender(Mail processedMail) {
        return processedMail.getMaybeSender()
            .asOptional()
            .map(address -> address.getLocalPart()
                .toLowerCase(Locale.US)
                .endsWith("-noreply"))
            .orElse(true);
    }

    private boolean isSentToSelf(Optional<MailAddress> maybeSender, MailAddress recipient) {
        return maybeSender
            .map(sender -> sender.equals(recipient))
            .orElse(false);
    }

    private void sendNotification(Mail processedMail, VacationInformation vacationInformation) {
        try {
            VacationReply vacationReply = VacationReply.builder(processedMail)
                .replyRecipient(vacationInformation.replyRecipient.getMailAddress())
                .receivedMailRecipient(vacationInformation.recipient())
                .vacation(vacationInformation.vacation)
                .build(mimeMessageBodyGenerator);

            if (registerNotification(vacationInformation)) {
                getMailetContext().sendMail(getSender(vacationInformation.recipient),
                    vacationReply.getRecipients(),
                    vacationReply.getMimeMessage());
            }
        } catch (MessagingException e) {
            LOGGER.warn("Failed to send JMAP vacation notification from {} to {}", vacationInformation.recipient(), vacationInformation.replyRecipient().getAsString(), e);
        }
    }

    /**
     * Registering before sending, atomically, lets only one of the mails processed at once send the reply.
     *
     * @return true when this mail is the one to reply to
     */
    private boolean registerNotification(VacationInformation vacationInformation) {
        try {
            return vacationService.registerNotificationIfAbsent(vacationInformation.accountId(),
                    vacationInformation.replyRecipient(),
                    vacationInformation.vacation().getToDate())
                .blockOptional()
                .orElse(true);
        } catch (RuntimeException e) {
            LOGGER.warn("Failed to register JMAP vacation notification from {} to {}, sending it anyway", vacationInformation.recipient(), vacationInformation.replyRecipient().getAsString(), e);
            return true;
        }
    }

    private MailAddress getSender(MailAddress recipient) {
        if (!useUserAsMailFrom) {
            return MailAddress.nullSender();
        }
        return recipient;
    }
}
