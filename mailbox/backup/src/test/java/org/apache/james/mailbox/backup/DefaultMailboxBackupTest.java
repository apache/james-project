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
package org.apache.james.mailbox.backup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.backup.ZipAssert.EntryChecks;
import org.apache.james.mailbox.backup.zip.EntryTypeExtraField;
import org.apache.james.mailbox.backup.zip.ZipArchivesLoader;
import org.apache.james.mailbox.backup.zip.Zipper;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.ByteSourceContent;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.fge.lambdas.Throwing;

import reactor.core.publisher.Mono;

class DefaultMailboxBackupTest implements MailboxMessageFixture {
    private static final int BUFFER_SIZE = 4096;
    private static final boolean FORCE_RESTORE = true;
    private static final String EXPECTED_ANNOTATIONS_DIR = "annotations";

    private final ArchiveService archiveService = new Zipper();
    private final MailArchivesLoader archiveLoader = new ZipArchivesLoader();

    private MailArchiveRestorer archiveRestorer;
    private MailboxManager mailboxManager;
    private DefaultMailboxBackup backup;

    private MailboxSession sessionUser;
    private MailboxSession sessionOtherUser;

    @BeforeEach
    void beforeEach() throws Exception {
        mailboxManager = InMemoryIntegrationResources.defaultResources().getMailboxManager();
        archiveRestorer = new ZipMailArchiveRestorer(mailboxManager, archiveLoader);
        backup = new DefaultMailboxBackup(mailboxManager, archiveService, archiveRestorer);
        sessionUser = mailboxManager.createSystemSession(USER);
        sessionOtherUser = mailboxManager.createSystemSession(OTHER_USER);
    }

    private void createMailboxWithMessages(MailboxSession session, MailboxPath mailboxPath, MessageManager.AppendCommand... messages) throws Exception {
        MailboxId mailboxId = mailboxManager.createMailbox(mailboxPath, session).get();
        Arrays.stream(messages).forEach(Throwing.consumer(message ->
                mailboxManager.getMailbox(mailboxId, session).appendMessage(message, session)
            )
        );
    }

    private void createMailbox(MailboxSession session, MailboxPath mailboxPath) throws Exception {
        createMailboxWithMessages(session, mailboxPath);
    }

    @Test
    void doBackupWithoutMailboxShouldStoreEmptyBackup() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);
        try (ZipAssert zipAssert = ZipAssert.assertThatZip(destination)) {
            zipAssert.containsOnlyEntriesMatching();
        }
    }

    @Test
    void doBackupWithoutMessageShouldStoreAnArchiveWithOnlyOneEntry() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        createMailbox(sessionUser, MAILBOX_PATH_USER1_MAILBOX1);

        backup.backupAccount(USERNAME_1, destination);
        try (ZipAssert zipAssert = ZipAssert.assertThatZip(destination)) {
            zipAssert.containsOnlyEntriesMatching(EntryChecks.hasName(MAILBOX_1_NAME + "/").isDirectory());
        }
    }

    @Test
    void doBackupMailboxWithAnnotationShouldStoreAnArchiveWithMailboxAndAnnotation() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        createMailbox(sessionUser, MAILBOX_PATH_USER1_MAILBOX1);
        mailboxManager.updateAnnotations(MAILBOX_PATH_USER1_MAILBOX1, sessionUser, WITH_ANNOTATION_1);

        backup.backupAccount(USERNAME_1, destination);
        try (ZipAssert zipAssert = ZipAssert.assertThatZip(destination)) {
            zipAssert.containsOnlyEntriesMatching(EntryChecks.hasName(MAILBOX_1_NAME + "/").isDirectory(),
                EntryChecks.hasName(MAILBOX_1_NAME + "/" + EXPECTED_ANNOTATIONS_DIR + "/").isDirectory(),
                EntryChecks.hasName(MAILBOX_1_NAME + "/" + EXPECTED_ANNOTATIONS_DIR + "/" + ANNOTATION_1_KEY.asString()).hasStringContent(ANNOTATION_1_CONTENT)
            );
        }
    }

    @Test
    void doBackupWithOneMessageShouldStoreAnArchiveWithTwoEntries() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        createMailboxWithMessages(sessionUser, MAILBOX_PATH_USER1_MAILBOX1, getMessage1AppendCommand());

        backup.backupAccount(USERNAME_1, destination);

        try (ZipAssert zipAssert = ZipAssert.assertThatZip(destination)) {
            zipAssert.containsOnlyEntriesMatching(
                EntryChecks.hasName(MAILBOX_1_NAME + "/").isDirectory(),
                EntryChecks.hasName(MESSAGE_ID_1.serialize()).hasStringContent(MESSAGE_CONTENT_1)
            );
        }
    }

    @Test
    void doBackupWithTwoMailboxesAndOneMessageShouldStoreAnArchiveWithThreeEntries() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        createMailboxWithMessages(sessionUser, MAILBOX_PATH_USER1_MAILBOX1, getMessage1AppendCommand());
        createMailbox(sessionUser, MAILBOX_PATH_USER1_MAILBOX2);

        backup.backupAccount(USERNAME_1, destination);

        try (ZipAssert zipAssert = ZipAssert.assertThatZip(destination)) {
            zipAssert.containsOnlyEntriesMatching(
                EntryChecks.hasName(MAILBOX_1_NAME + "/").isDirectory(),
                EntryChecks.hasName(MAILBOX_2_NAME + "/").isDirectory(),
                EntryChecks.hasName(MESSAGE_ID_1.serialize()).hasStringContent(MESSAGE_CONTENT_1)
            );
        }
    }

    @Test
    void doBackupShouldOnlyArchiveTheMailboxOfTheUser() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);

        createMailboxWithMessages(sessionUser, MAILBOX_PATH_USER1_MAILBOX1, getMessage1AppendCommand());
        createMailboxWithMessages(sessionOtherUser, MAILBOX_PATH_OTHER_USER_MAILBOX1, getMessage1OtherUserAppendCommand());

        backup.backupAccount(USERNAME_1, destination);
        try (ZipAssert zipAssert = ZipAssert.assertThatZip(destination)) {
            zipAssert.containsOnlyEntriesMatching(
                EntryChecks.hasName(MAILBOX_1_NAME + "/").isDirectory(),
                EntryChecks.hasName(MESSAGE_ID_1.serialize()).hasStringContent(MESSAGE_CONTENT_1)
            );
        }
    }

    @Test
    void backupEmptyAccountThenRestoringItInUser2AccountShouldFailAndCreateNoElements() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);

        InputStream source = new ByteArrayInputStream(destination.toByteArray());
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, !FORCE_RESTORE)).block();
        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.FAILED);
        List<DefaultMailboxBackup.MailAccountContent> content = backup.getAccountContentForUser(sessionOtherUser);

        assertThat(content).isEmpty();
    }

    @Test
    void backupAccountWithOneMailboxThenRestoringItInUser2AccountShouldCreateOneMailbox() throws Exception {
        createMailbox(sessionUser, MAILBOX_PATH_USER1_MAILBOX1);

        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);

        InputStream source = new ByteArrayInputStream(destination.toByteArray());
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, !FORCE_RESTORE)).block();
        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.DONE);

        List<DefaultMailboxBackup.MailAccountContent> content = backup.getAccountContentForUser(sessionOtherUser);

        assertThat(content).hasSize(1);
        DefaultMailboxBackup.MailAccountContent mailAccountContent = content.get(0);
        Mailbox mailbox = mailAccountContent.getMailboxWithAnnotations().mailbox;
        assertThat(mailbox.getName()).isEqualTo(MAILBOX_1_NAME);
        assertThat(mailAccountContent.getMessages().count()).isEqualTo(0);
    }

    @Test
    void restoringAccountInNonEmptyAccountShouldNotBeDone() throws Exception {
        createMailbox(sessionUser, MAILBOX_PATH_USER1_MAILBOX1);
        createMailbox(sessionOtherUser, MAILBOX_PATH_OTHER_USER_MAILBOX1);

        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);

        InputStream source = new ByteArrayInputStream(destination.toByteArray());
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, !FORCE_RESTORE)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.NON_EMPTY_RECEIVER_ACCOUNT);
    }

    @Test
    void restoringAccountInNonEmptyAccountWithForceShouldDeleteExistingAndRestore() throws Exception {
        createMailbox(sessionUser, MAILBOX_PATH_USER1_MAILBOX1);
        createMailbox(sessionOtherUser, MAILBOX_PATH_OTHER_USER_MAILBOX1);

        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);

        InputStream source = new ByteArrayInputStream(destination.toByteArray());
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, true)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.DONE);

        List<DefaultMailboxBackup.MailAccountContent> content = backup.getAccountContentForUser(sessionOtherUser);

        assertThat(content).hasSize(1);
        DefaultMailboxBackup.MailAccountContent mailAccountContent = content.get(0);
        Mailbox mailbox = mailAccountContent.getMailboxWithAnnotations().mailbox;
        assertThat(mailbox.getName()).isEqualTo(MAILBOX_1_NAME);
        assertThat(mailAccountContent.getMessages().count()).isEqualTo(0);
    }

    @Test
    void forceRestoringANonZipContentShouldFailAndKeepExistingMailboxes() throws Exception {
        createMailbox(sessionOtherUser, MAILBOX_PATH_OTHER_USER_MAILBOX1);

        InputStream source = new ByteArrayInputStream("This is not a zip archive but some plain text content\r\n".getBytes(StandardCharsets.UTF_8));
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, FORCE_RESTORE)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.FAILED);
        assertThat(backup.getAccountContentForUser(sessionOtherUser)).hasSize(1);
    }

    @Test
    void forceRestoringAnArchiveWithoutMailboxShouldFailAndKeepExistingMailboxes() throws Exception {
        createMailbox(sessionOtherUser, MAILBOX_PATH_OTHER_USER_MAILBOX1);
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);

        InputStream source = new ByteArrayInputStream(destination.toByteArray());
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, FORCE_RESTORE)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.FAILED);
        assertThat(backup.getAccountContentForUser(sessionOtherUser)).hasSize(1);
    }

    @Test
    void restoringATruncatedArchiveShouldFail() throws Exception {
        createMailboxWithMessages(sessionUser, MAILBOX_PATH_USER1_MAILBOX1, getMessage1AppendCommand());
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);
        byte[] archive = destination.toByteArray();
        int centralDirectoryStart = indexOf(archive, new byte[] {'P', 'K', 1, 2});

        InputStream source = new ByteArrayInputStream(Arrays.copyOf(archive, centralDirectoryStart - 20));
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, !FORCE_RESTORE)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.FAILED);
    }

    @Test
    void forceRestoringAnArchiveTruncatedInsideAnEntryShouldFailAndKeepExistingMailboxes() throws Exception {
        createMailbox(sessionOtherUser, MAILBOX_PATH_OTHER_USER_MAILBOX1);
        createMailboxWithMessages(sessionUser, MAILBOX_PATH_USER1_MAILBOX1, getMessage1AppendCommand());
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);
        byte[] archive = destination.toByteArray();
        int centralDirectoryStart = indexOf(archive, new byte[] {'P', 'K', 1, 2});

        InputStream source = new ByteArrayInputStream(Arrays.copyOf(archive, centralDirectoryStart - 20));
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, FORCE_RESTORE)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.FAILED);
        assertThat(backup.getAccountContentForUser(sessionOtherUser))
            .extracting(content -> content.getMailboxWithAnnotations().mailbox.getName())
            .containsExactly(MAILBOX_OTHER_USER_NAME);
    }

    @Test
    void forceRestoringAnArchiveTruncatedBetweenEntriesShouldFailAndKeepExistingMailboxes() throws Exception {
        createMailbox(sessionOtherUser, MAILBOX_PATH_OTHER_USER_MAILBOX1);
        createMailboxWithMessages(sessionUser, MAILBOX_PATH_USER1_MAILBOX1, getMessage1AppendCommand());
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);
        byte[] archive = destination.toByteArray();
        int centralDirectoryStart = indexOf(archive, new byte[] {'P', 'K', 1, 2});

        InputStream source = new ByteArrayInputStream(Arrays.copyOf(archive, centralDirectoryStart));
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, FORCE_RESTORE)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.FAILED);
        assertThat(backup.getAccountContentForUser(sessionOtherUser))
            .extracting(content -> content.getMailboxWithAnnotations().mailbox.getName())
            .containsExactly(MAILBOX_OTHER_USER_NAME);
    }

    @Test
    void forceRestoringAnArchiveWhoseMailboxEntryHasNoMailboxIdShouldFailAndKeepExistingMailboxes() throws Exception {
        createMailbox(sessionOtherUser, MAILBOX_PATH_OTHER_USER_MAILBOX1);
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(destination)) {
            ZipArchiveEntry mailboxEntry = new ZipArchiveEntry(MAILBOX_1_NAME + "/");
            mailboxEntry.addExtraField(EntryTypeExtraField.TYPE_MAILBOX);
            zip.putArchiveEntry(mailboxEntry);
            zip.closeArchiveEntry();
        }

        InputStream source = new ByteArrayInputStream(destination.toByteArray());
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, FORCE_RESTORE)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.FAILED);
        assertThat(backup.getAccountContentForUser(sessionOtherUser))
            .extracting(content -> content.getMailboxWithAnnotations().mailbox.getName())
            .containsExactly(MAILBOX_OTHER_USER_NAME);
    }

    private static int indexOf(byte[] content, byte[] pattern) {
        for (int i = 0; i <= content.length - pattern.length; i++) {
            if (Arrays.equals(content, i, i + pattern.length, pattern, 0, pattern.length)) {
                return i;
            }
        }
        throw new IllegalArgumentException("Pattern not found");
    }

    @Test
    void backupAccountWithTwoMailboxesThenRestoringItInUser2AccountShouldCreateTwoMailboxes() throws Exception {
        createMailbox(sessionUser, MAILBOX_PATH_USER1_MAILBOX1);
        createMailbox(sessionUser, MAILBOX_PATH_USER1_MAILBOX2);

        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        backup.backupAccount(USERNAME_1, destination);

        InputStream source = new ByteArrayInputStream(destination.toByteArray());
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, !FORCE_RESTORE)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.DONE);

        List<DefaultMailboxBackup.MailAccountContent> content = backup.getAccountContentForUser(sessionOtherUser);

        assertThat(content).hasSize(2);
        DefaultMailboxBackup.MailAccountContent contentMailbox1 = content.get(0);
        Mailbox mailbox1 = contentMailbox1.getMailboxWithAnnotations().mailbox;
        assertThat(mailbox1.getName()).isEqualTo(MAILBOX_1_NAME);
        assertThat(contentMailbox1.getMessages().count()).isEqualTo(0);

        DefaultMailboxBackup.MailAccountContent contentMailbox2 = content.get(1);
        Mailbox mailbox2 = contentMailbox2.getMailboxWithAnnotations().mailbox;
        assertThat(mailbox2.getName()).isEqualTo(MAILBOX_2_NAME);
        assertThat(contentMailbox2.getMessages().count()).isEqualTo(0);
    }

    @Test
    void doRestoreWithTwoMailboxesAndOneMessageBackupShouldRestoreEntries() throws Exception {
        ByteArrayOutputStream destination = new ByteArrayOutputStream(BUFFER_SIZE);
        createMailboxWithMessages(sessionUser, MAILBOX_PATH_USER1_MAILBOX1, getMessage1AppendCommand());
        createMailboxWithMessages(sessionUser, MAILBOX_PATH_USER1_MAILBOX2, getMessage1AppendCommand());

        backup.backupAccount(USERNAME_1, destination);

        InputStream source = new ByteArrayInputStream(destination.toByteArray());
        MailboxBackup.BackupStatus backupStatus = Mono.from(backup.restore(USERNAME_2, source, !FORCE_RESTORE)).block();

        assertThat(backupStatus).isEqualTo(MailboxBackup.BackupStatus.DONE);

        List<DefaultMailboxBackup.MailAccountContent> content = backup.getAccountContentForUser(sessionOtherUser);

        assertThat(content).hasSize(2);
        DefaultMailboxBackup.MailAccountContent contentMailbox1 = content.get(0);
        Mailbox mailbox1 = contentMailbox1.getMailboxWithAnnotations().mailbox;
        assertThat(mailbox1.getName()).isEqualTo(MAILBOX_1_NAME);
        assertThat(contentMailbox1.getMessages().count()).isEqualTo(1);

        DefaultMailboxBackup.MailAccountContent contentMailbox2 = content.get(1);
        Mailbox mailbox2 = contentMailbox2.getMailboxWithAnnotations().mailbox;
        assertThat(mailbox2.getName()).isEqualTo(MAILBOX_2_NAME);
        assertThat(contentMailbox2.getMessages().count()).isEqualTo(1);
    }

    private MessageManager.AppendCommand getMessage1AppendCommand() throws IOException {
        return MessageManager.AppendCommand.builder()
            .withFlags(flags1)
            .build(ByteSourceContent.of(MESSAGE_1.getFullContent()));
    }

    private MessageManager.AppendCommand getMessage1OtherUserAppendCommand() throws IOException {
        return MessageManager.AppendCommand.builder()
            .withFlags(flags1)
            .build(ByteSourceContent.of(MESSAGE_1_OTHER_USER.getFullContent()));
    }

}
