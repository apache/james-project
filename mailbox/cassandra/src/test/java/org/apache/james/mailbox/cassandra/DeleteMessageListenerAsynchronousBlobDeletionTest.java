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

package org.apache.james.mailbox.cassandra;

import static com.datastax.oss.driver.api.querybuilder.QueryBuilder.selectFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.Mockito.mock;

import java.util.List;

import org.apache.james.backends.cassandra.CassandraCluster;
import org.apache.james.backends.cassandra.CassandraClusterExtension;
import org.apache.james.backends.cassandra.init.configuration.CassandraConfiguration;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.BlobStoreCacheCallback;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.cassandra.BlobTables;
import org.apache.james.core.Username;
import org.apache.james.events.EventBusTestFixture;
import org.apache.james.events.EventCollector;
import org.apache.james.events.InVMEventBus;
import org.apache.james.events.MemoryEventDeadLetters;
import org.apache.james.events.delivery.InVmEventDelivery;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.cassandra.ids.CassandraMessageId;
import org.apache.james.mailbox.cassandra.mail.CassandraMessageDAOV3;
import org.apache.james.mailbox.cassandra.mail.MailboxAggregateModule;
import org.apache.james.mailbox.events.MailboxEvents.MessageContentDeletionEvent;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.store.MailboxBlobDeletionMode;
import org.apache.james.mailbox.store.mail.MessageMapper;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.util.ClassLoaderUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.google.common.collect.ImmutableList;

class DeleteMessageListenerAsynchronousBlobDeletionTest {
    @RegisterExtension
    static CassandraClusterExtension cassandra = new CassandraClusterExtension(MailboxAggregateModule.MODULE_WITH_QUOTA);

    private CassandraMailboxManager mailboxManager;
    private EventCollector contentDeletionEvents;
    private MailboxSession session;
    private MessageManager inboxManager;
    private MessageManager otherBoxManager;

    @BeforeEach
    void setUp() throws Exception {
        InVMEventBus contentDeletionEventBus = new InVMEventBus(new InVmEventDelivery(new RecordingMetricFactory()), EventBusTestFixture.RETRY_BACKOFF_CONFIGURATION, new MemoryEventDeadLetters());
        contentDeletionEvents = new EventCollector();
        contentDeletionEventBus.register(contentDeletionEvents);
        mailboxManager = CassandraMailboxManagerProvider.provideMailboxManager(cassandra.getCassandraCluster(), contentDeletionEventBus,
            MailboxBlobDeletionMode.ASYNCHRONOUS);

        session = mailboxManager.createSystemSession(Username.of("bob@domain.tld"));
        MailboxId inboxId = mailboxManager.createMailbox(MailboxPath.inbox(session), session).get();
        inboxManager = mailboxManager.getMailbox(inboxId, session);
        MailboxId otherId = mailboxManager.createMailbox(MailboxPath.forUser(session.getUser(), "other"), session).get();
        otherBoxManager = mailboxManager.getMailbox(otherId, session);
    }

    @Test
    void deleteUnreferencedMessageShouldLeaveHeaderAndBodyBlobsToTheContentDeletionListener(CassandraCluster cassandraCluster) throws Exception {
        MessageManager.AppendResult appendResult = appendMessage();

        inboxManager.delete(ImmutableList.of(appendResult.getId().getUid()), session);

        MessageContentDeletionEvent event = singleContentDeletionEvent();
        assertSoftly(softly -> {
            softly.assertThat(event.deferredBlobDeletion()).isTrue();
            softly.assertThat(storedBlobIds(cassandraCluster)).containsOnly(event.headerBlobId().get(), event.bodyBlobId());
            softly.assertThat(messageDAO(cassandraCluster).retrieveMessage((CassandraMessageId) appendResult.getId().getMessageId(), MessageMapper.FetchType.METADATA)
                .blockOptional()).isEmpty();
        });
    }

    @Test
    void deleteMailboxShouldLeaveHeaderAndBodyBlobsOfUnreferencedMessagesToTheContentDeletionListener(CassandraCluster cassandraCluster) throws Exception {
        appendMessage();

        mailboxManager.deleteMailbox(inboxManager.getId(), session);

        MessageContentDeletionEvent event = singleContentDeletionEvent();
        assertSoftly(softly -> {
            softly.assertThat(event.deferredBlobDeletion()).isTrue();
            softly.assertThat(storedBlobIds(cassandraCluster)).containsOnly(event.headerBlobId().get(), event.bodyBlobId());
        });
    }

    @Test
    void deleteReferencedMessageShouldNotDeferBlobDeletion() throws Exception {
        MessageManager.AppendResult appendResult = appendMessage();
        mailboxManager.copyMessages(MessageRange.all(), inboxManager.getId(), otherBoxManager.getId(), session);

        inboxManager.delete(ImmutableList.of(appendResult.getId().getUid()), session);

        assertThat(singleContentDeletionEvent().deferredBlobDeletion()).isFalse();
    }

    private MessageManager.AppendResult appendMessage() throws Exception {
        return inboxManager.appendMessage(MessageManager.AppendCommand.builder()
            .build(ClassLoaderUtils.getSystemResourceAsByteArray("eml/emailWithOnlyAttachment.eml")), session);
    }

    private MessageContentDeletionEvent singleContentDeletionEvent() {
        assertThat(contentDeletionEvents.getEvents()).hasSize(1);
        return (MessageContentDeletionEvent) contentDeletionEvents.getEvents().iterator().next();
    }

    private List<String> storedBlobIds(CassandraCluster cassandraCluster) {
        return cassandraCluster.getConf().execute(selectFrom(BlobTables.DefaultBucketBlobTable.TABLE_NAME).column(BlobTables.DefaultBucketBlobTable.ID).build())
            .all()
            .stream()
            .map(row -> row.getString(BlobTables.DefaultBucketBlobTable.ID))
            .toList();
    }

    private CassandraMessageDAOV3 messageDAO(CassandraCluster cassandraCluster) {
        return new CassandraMessageDAOV3(
            cassandraCluster.getConf(),
            cassandraCluster.getTypesProvider(),
            mock(BlobStore.class),
            mock(BlobStoreDAO.class),
            new PlainBlobId.Factory(),
            CassandraConfiguration.DEFAULT_CONFIGURATION,
            BlobStoreCacheCallback.NOOP);
    }
}
