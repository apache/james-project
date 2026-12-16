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

import java.io.InputStream;

import org.apache.commons.io.IOUtils;
import org.apache.james.core.Username;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.task.Task;
import org.apache.james.vault.search.Query;
import org.reactivestreams.Publisher;

import reactor.core.publisher.Mono;

public interface DeletedMessageVault {
    Publisher<Void> append(DeletedMessage deletedMessage, InputStream mimeMessage);

    Publisher<InputStream> loadMimeMessage(Username username, MessageId messageId);

    default Publisher<Boolean> contains(Username username, MessageId messageId) {
        return Mono.from(loadMimeMessage(username, messageId))
            .map(mimeMessage -> {
                IOUtils.closeQuietly(mimeMessage);
                return true;
            })
            .defaultIfEmpty(false);
    }

    Publisher<Void> delete(Username username, MessageId messageId);

    Publisher<DeletedMessage> search(Username username, Query query);

    Task deleteExpiredMessagesTask();
}
