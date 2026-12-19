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

package org.apache.james.vault;

import org.apache.james.backends.cassandra.CassandraClusterExtension;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.cassandra.CassandraBlobStoreFactory;
import org.apache.james.events.EventBus;
import org.apache.james.mailbox.cassandra.CassandraMailboxManagerProvider;
import org.apache.james.mailbox.cassandra.mail.MailboxAggregateModule;
import org.apache.james.mailbox.store.MailboxBlobDeletionMode;
import org.apache.james.mailbox.store.StoreMailboxManager;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.junit.jupiter.api.extension.RegisterExtension;

class CassandraDeletedMessageVaultWithoutDeduplicationTest extends DeletedMessageVaultWithoutDeduplicationContract {
    @RegisterExtension
    static CassandraClusterExtension cassandraCluster = new CassandraClusterExtension(MailboxAggregateModule.MODULE_WITH_QUOTA);

    @Override
    protected StoreMailboxManager mailboxManager(EventBus contentDeletionEventBus) {
        return CassandraMailboxManagerProvider.provideMailboxManager(cassandraCluster.getCassandraCluster(), contentDeletionEventBus,
            MailboxBlobDeletionMode.ASYNCHRONOUS);
    }

    @Override
    protected BlobStore blobStore() {
        return CassandraBlobStoreFactory.forTesting(cassandraCluster.getCassandraCluster().getConf(), new RecordingMetricFactory())
            .passthrough();
    }
}
