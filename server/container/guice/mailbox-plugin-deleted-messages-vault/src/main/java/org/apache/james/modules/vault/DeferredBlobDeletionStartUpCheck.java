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

package org.apache.james.modules.vault;

import java.util.Set;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.apache.james.events.EventListener;
import org.apache.james.lifecycle.api.StartUpCheck;
import org.apache.james.mailbox.store.MailboxBlobDeletionMode;
import org.apache.james.vault.DeletedMessageVaultDeletionListener;

/**
 * With {@link MailboxBlobDeletionMode#ASYNCHRONOUS}, the mailbox leaves header and body blobs to the deleted message
 * vault listener. Without that listener on the content deletion event bus, nothing would ever delete them.
 */
public class DeferredBlobDeletionStartUpCheck implements StartUpCheck {
    public static final String CONTENT_DELETION = "contentDeletion";
    private static final String CHECK_NAME = "deferred-blob-deletion";

    private final MailboxBlobDeletionMode blobDeletionMode;
    private final Set<EventListener.ReactiveGroupEventListener> contentDeletionListeners;

    @Inject
    public DeferredBlobDeletionStartUpCheck(MailboxBlobDeletionMode blobDeletionMode,
                                            @Named(CONTENT_DELETION) Set<EventListener.ReactiveGroupEventListener> contentDeletionListeners) {
        this.blobDeletionMode = blobDeletionMode;
        this.contentDeletionListeners = contentDeletionListeners;
    }

    @Override
    public CheckResult check() {
        if (blobDeletionMode == MailboxBlobDeletionMode.ASYNCHRONOUS && !hasVaultListener()) {
            return CheckResult.builder()
                .checkName(CHECK_NAME)
                .resultType(ResultType.BAD)
                .description("MailboxBlobDeletionMode is ASYNCHRONOUS but no DeletedMessageVaultDeletionListener is registered " +
                    "on the content deletion event bus: header and body blobs of deleted messages would never be deleted")
                .build();
        }
        return CheckResult.builder()
            .checkName(CHECK_NAME)
            .resultType(ResultType.GOOD)
            .build();
    }

    private boolean hasVaultListener() {
        return contentDeletionListeners.stream()
            .anyMatch(DeletedMessageVaultDeletionListener.class::isInstance);
    }

    @Override
    public String checkName() {
        return CHECK_NAME;
    }
}
