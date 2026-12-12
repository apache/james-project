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

package org.apache.james.mailbox.cassandra.mail.task;

import java.util.function.Function;

import jakarta.inject.Inject;

import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.cassandra.ids.CassandraId;
import org.apache.james.mailbox.cassandra.mail.ACLMapper;
import org.apache.james.mailbox.cassandra.mail.CassandraMailboxDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraMessageIdDAO;
import org.apache.james.mailbox.cassandra.mail.CassandraMessageMetadata;
import org.apache.james.mailbox.exception.MailboxException;
import org.apache.james.mailbox.exception.OverQuotaException;
import org.apache.james.mailbox.model.ComposedMessageId;
import org.apache.james.mailbox.model.ComposedMessageIdWithMetaData;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailbox.store.StoreMessageIdManager;
import org.apache.james.task.Task;
import org.apache.james.util.ReactorUtils;
import org.apache.james.util.lambdas.Throwing;
import org.apache.james.util.streams.Limit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class MailboxMergingTaskRunner {
    private static final Logger LOGGER = LoggerFactory.getLogger(MailboxMergingTaskRunner.class);

    private final StoreMessageIdManager messageIdManager;
    private final CassandraMessageIdDAO cassandraMessageIdDAO;
    private final CassandraMailboxDAO mailboxDAO;
    private final ACLMapper aclMapper;
    private final MailboxSession mailboxSession;

    @Inject
    public MailboxMergingTaskRunner(MailboxManager mailboxManager, StoreMessageIdManager messageIdManager, CassandraMessageIdDAO cassandraMessageIdDAO, CassandraMailboxDAO mailboxDAO, ACLMapper aclMapper) {
        this.mailboxSession = mailboxManager.createSystemSession(Username.of("task"));
        this.messageIdManager = messageIdManager;
        this.cassandraMessageIdDAO = cassandraMessageIdDAO;
        this.mailboxDAO = mailboxDAO;
        this.aclMapper = aclMapper;
    }

    public Task.Result run(CassandraId oldMailboxId, CassandraId newMailboxId, MailboxMergingTask.Context context) {
        return runReactive(oldMailboxId, newMailboxId, context)
            .block();
    }

    public Mono<Task.Result> runReactive(CassandraId oldMailboxId, CassandraId newMailboxId, MailboxMergingTask.Context context) {
        return moveMessages(oldMailboxId, newMailboxId, mailboxSession, context)
            .flatMap(onMoveCompleteOperations(oldMailboxId, newMailboxId));
    }

    private Function<Task.Result, Mono<Task.Result>> onMoveCompleteOperations(CassandraId oldMailboxId, CassandraId newMailboxId) {
        return result -> {
            if (result == Task.Result.COMPLETED) {
                return mergeRights(oldMailboxId, newMailboxId)
                    .then(mailboxDAO.delete(oldMailboxId))
                    .thenReturn(result)
                    .onErrorResume(e -> {
                        LOGGER.error("Error while executing move completion operation", e);
                        return Mono.just(Task.Result.PARTIAL);
                    });
            }
            return Mono.just(result);
        };
    }

    private Mono<Task.Result> moveMessages(CassandraId oldMailboxId, CassandraId newMailboxId, MailboxSession session, MailboxMergingTask.Context context) {
        return cassandraMessageIdDAO.retrieveMessages(oldMailboxId, MessageRange.all(), Limit.unlimited())
            .map(CassandraMessageMetadata::getComposedMessageId)
            .map(ComposedMessageIdWithMetaData::getComposedMessageId)
            .flatMap(messageId -> moveMessage(newMailboxId, messageId, session, context), ReactorUtils.DEFAULT_CONCURRENCY)
            .reduce(Task.Result.COMPLETED, Task::combine);
    }

    private Mono<Task.Result> moveMessage(CassandraId newMailboxId, ComposedMessageId composedMessageId, MailboxSession session, MailboxMergingTask.Context context) {
        return messageIdManager.setInMailboxesNoCheck(composedMessageId.getMessageId(), newMailboxId, session)
            .then(Mono.fromCallable(() -> {
                context.incrementMovedCount();
                return Task.Result.COMPLETED;
            }))
            .onErrorResume(OverQuotaException.class, e -> {
                LOGGER.warn("Failed moving message {} due to quota error", composedMessageId.getMessageId(), e);
                context.incrementFailedCount();
                return Mono.just(Task.Result.PARTIAL);
            })
            .onErrorResume(MailboxException.class, e -> {
                LOGGER.warn("Failed moving message {}", composedMessageId.getMessageId(), e);
                context.incrementFailedCount();
                return Mono.just(Task.Result.PARTIAL);
            });
    }

    private Mono<Void> mergeRights(CassandraId oldMailboxId, CassandraId newMailboxId) {
            return Flux.concat(
                    aclMapper.getACL(oldMailboxId),
                    aclMapper.getACL(newMailboxId))
                .reduce(Throwing.biFunction(MailboxACL::union))
                .flatMap(union -> aclMapper.setACL(newMailboxId, union))
                .then();
    }
}
