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

import static org.apache.james.mailbox.MessageManager.MailboxMetaData.RecentMode.IGNORE;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.mail.MessagingException;

import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.mailbox.DefaultMailboxes;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.acl.UnionMailboxACLResolver;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxMetaData;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.search.ExactNameCaseInsensitive;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.user.api.UsersRepository;
import org.apache.james.user.api.UsersRepositoryException;
import org.apache.james.util.lambdas.Throwing;
import org.apache.mailet.Mail;
import org.apache.mailet.StorageDirective;
import org.apache.mailet.base.GenericMailet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;

/**
 * SubAddressing positions a storage directive for the folder this email will be delivered in if the following criteria are met:
 * - the sender has requested the storage directive by sending the mail to <strong>`recipient+folder@domain`</strong> instead of just `recipient@domain` ;
 * - the folder <strong>exists</strong> and the recipient has <strong>allowed</strong> the sender to send a mail to that specific folder ;
 * - the folder is <strong>not</strong> a Templates folder: a folder whose last hierarchy level is named `Templates` (case insensitive),
 * at any depth, never receives mails through sub-addressing, whatever its rights.
 *
 * These directives are used by <strong>LocalDelivery</strong> mailet when adding the email to the recipients mailboxes.
 *
 * The storage directive is recognized when a specific character or character sequence is present in the local part of the recipient address. <strong>By default, it is "+"</strong>.
 * If the sender is not allowed to send a mail to the specified folder, or if that folder is a Templates folder, then the mail is delivered in the recipient's inbox.
 * Likewise, if the storage directive is empty or absent, the mail will simply be delivered in the recipient's inbox.
 * Thus,
 * - a mail sent to `recipient+folder@domain` will be delivered to recipient's folder `folder` if allowed ;
 * - a mail sent to `recipient+my-super-folder@domain` will be delivered to recipient's folder `my-super-folder` if allowed ;
 * - a mail sent to `recipient@domain` or `recipient+@domain` will be delivered to recipient's inbox.
 *
 * Any user can position rights for other users and for its different folders. They may create whitelists or blacklists, for one or several folders.
 * In the case where the sender is unknown, the mail will be delivered in the specified folder only if the recipient has allowed everyone for that folder.
 */
public class SubAddressing extends GenericMailet {
    private static final Logger LOG = LoggerFactory.getLogger(SubAddressing.class);
    private static final Username NO_ASSOCIATED_USER = null;

    private final UsersRepository usersRepository;
    private final MailboxManager mailboxManager;

    @Inject
    public SubAddressing(UsersRepository usersRepository, @Named("mailboxmanager") MailboxManager mailboxManager) {
        this.usersRepository = usersRepository;
        this.mailboxManager = mailboxManager;
    }

    @Override
    public void service(Mail mail) throws MessagingException {
        mail.getRecipients().forEach(recipient ->
            recipient.getLocalPartDetails(UsersRepository.LOCALPART_DETAIL_DELIMITER)
                .ifPresent(Throwing.consumer(targetFolder -> postIfHasRight(
                        mail,
                        recipient.stripDetails(UsersRepository.LOCALPART_DETAIL_DELIMITER),
                        getPathWithCorrectCase(recipient, targetFolder)))));
    }

    // protected for being extended by extensions that provides non #private email-addressable entities
    protected Optional<MailboxPath> getPathWithCorrectCase(MailAddress recipient, String encodedTargetFolder) throws UsersRepositoryException, MailboxException {
        Username recipientUsername = usersRepository.getUsername(recipient);
        MailboxSession session = mailboxManager.createSystemSession(recipientUsername);
        String decodedTargetFolder = URLDecoder.decode(encodedTargetFolder, StandardCharsets.UTF_8);

        Comparator<MailboxPath> exactMatchFirst = Comparator.comparing(mailboxPath -> mailboxPath.getName().equals(decodedTargetFolder) ? 0 : 1);

        return mailboxManager.search(
                        MailboxQuery.privateMailboxesBuilder(session).expression(new ExactNameCaseInsensitive(decodedTargetFolder)).build(),
                        session)
                .toStream()
                .map(MailboxMetaData::getPath)
                .sorted(exactMatchFirst)
                .findFirst()
                .or(() -> {
                    LOG.info("{}'s subfolder `{}` was tried to be addressed but it does not exist", recipient, decodedTargetFolder);
                    return Optional.empty();
                });
    }

    protected void postIfHasRight(Mail mail, MailAddress recipient, Optional<MailboxPath> targetFolderPath) throws UsersRepositoryException, MailboxException {
        // Checked apart from the rights, so that extensions overriding hasPostRight keep it
        if (targetFolderPath.isPresent() && isTemplatesFolder(recipient, targetFolderPath.get())) {
            LOG.info("{} tried to address {}'s subfolder `{}` but Templates folders cannot be targeted by sub-addressing",
                mail.getMaybeSender().toString(), recipient, targetFolderPath.get());
            return;
        }
        if (hasPostRight(mail, recipient, targetFolderPath)) {
            StorageDirective.builder().targetFolders(ImmutableList.of(targetFolderPath.get().getName())).build()
                .encodeAsAttributes(usersRepository.getUsername(recipient))
                .forEach(mail::setAttribute);
        } else {
            LOG.info("{} tried to address {}'s subfolder `{}` but they did not have the right to",
                mail.getMaybeSender().toString(), recipient, targetFolderPath);
        }
    }

    protected Boolean hasPostRight(Mail mail, MailAddress recipient, Optional<MailboxPath> targetFolderPath) throws MailboxException, UsersRepositoryException {
        try {
            return targetFolderPath.isPresent() && resolvePostRight(retrieveMailboxACL(recipient, targetFolderPath.get()), mail.loggedInUser(), recipient);
        } catch (MailboxNotFoundException e) {
            LOG.info("{}'s subfolder `{}` was tried to be addressed but it does not exist", recipient, targetFolderPath);
            return false;
        }
    }

    private boolean isTemplatesFolder(MailAddress recipient, MailboxPath targetFolderPath) throws UsersRepositoryException {
        char delimiter = mailboxManager.createSystemSession(usersRepository.getUsername(recipient)).getPathDelimiter();
        return targetFolderPath.getName(delimiter).equalsIgnoreCase(DefaultMailboxes.TEMPLATES);
    }

    private MailboxACL retrieveMailboxACL(MailAddress recipient, MailboxPath targetFolderPath) throws MailboxException, UsersRepositoryException {
        Username recipientUsername = usersRepository.getUsername(recipient);
        MailboxSession session = mailboxManager.createSystemSession(recipientUsername);

        return mailboxManager.getMailbox(targetFolderPath, session)
            .getMetaData(IGNORE, session, MessageManager.MailboxMetaData.FetchGroup.NO_COUNT)
            .getACL();
    }

    // The envelope sender is not authenticated: rights are resolved for the authenticated user, else only "anyone" applies
    private boolean resolvePostRight(MailboxACL acl, Optional<Username> loggedInUser, MailAddress recipient) throws UnsupportedRightException, UsersRepositoryException {
        return new UnionMailboxACLResolver().resolveRights(
                loggedInUser.orElse(NO_ASSOCIATED_USER), acl, usersRepository.getUsername(recipient))
            .contains(MailboxACL.Right.Post);
    }
}
