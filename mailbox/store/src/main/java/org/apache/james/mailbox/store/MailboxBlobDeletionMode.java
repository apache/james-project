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

package org.apache.james.mailbox.store;

/**
 * Who deletes the header and body blobs of a message that is no longer referenced.
 */
public enum MailboxBlobDeletionMode {
    /**
     * The mailbox deletes them while handling the deletion.
     */
    SYNCHRONOUS,
    /**
     * The mailbox leaves them. Once it deleted the message, it sends a second MessageContentDeletionEvent flagged
     * {@code messageDeleted}: the listener of the content deletion event bus that reads them (the deleted message vault)
     * copies the message if needed, then deletes them.
     */
    ASYNCHRONOUS;

    public boolean defersBlobDeletion() {
        return this == ASYNCHRONOUS;
    }
}
