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

package org.apache.james.vault.metadata;

import org.apache.james.blob.api.BucketName;
import org.apache.james.core.Username;
import org.apache.james.mailbox.model.MessageId;
import org.reactivestreams.Publisher;

public interface DeletedMessageMetadataVault {
    Publisher<Void> store(DeletedMessageWithStorageInformation deletedMessage);

    Publisher<Void> removeMetadataRelatedToBucket(BucketName bucketName);

    Publisher<Void> remove(BucketName bucketName, Username username, MessageId messageId);

    /**
     * Returns a value only for a message {@link #listMessages(BucketName, Username)} lists: the deletion listener
     * does not copy a message found here again, so a half-written entry must stay invisible.
     */
    Publisher<StorageInformation> retrieveStorageInformation(Username username, MessageId messageId);

    /**
     * Also returns a half-written entry, which {@link #retrieveStorageInformation(Username, MessageId)} hides: deleting a
     * message must delete its blob whether or not its metadata was fully written.
     */
    default Publisher<StorageInformation> retrieveStorageInformationToDelete(Username username, MessageId messageId) {
        return retrieveStorageInformation(username, messageId);
    }

    Publisher<DeletedMessageWithStorageInformation> listMessages(BucketName bucketName, Username username);

    Publisher<BucketName> listRelatedBuckets();
}
