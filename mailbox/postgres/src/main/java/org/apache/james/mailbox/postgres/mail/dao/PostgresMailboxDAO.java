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

package org.apache.james.mailbox.postgres.mail.dao;

import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.MAILBOX_ACL;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.MAILBOX_ACL_VERSION;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.MAILBOX_HIGHEST_MODSEQ;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.MAILBOX_ID;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.MAILBOX_LAST_UID;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.MAILBOX_NAME;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.MAILBOX_NAMESPACE;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.MAILBOX_NAME_USER_NAME_NAMESPACE_UNIQUE_CONSTRAINT;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.MAILBOX_UID_VALIDITY;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.TABLE_NAME;
import static org.apache.james.mailbox.postgres.mail.PostgresMailboxDataDefinition.PostgresMailboxTable.USER_NAME;
import static org.jooq.impl.DSL.coalesce;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.james.backends.postgres.utils.PostgresExecutor;
import org.apache.james.core.Username;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.ModSeq;
import org.apache.james.mailbox.exception.MailboxExistsException;
import org.apache.james.mailbox.exception.MailboxNotFoundException;
import org.apache.james.mailbox.exception.UnsupportedRightException;
import org.apache.james.mailbox.model.Mailbox;
import org.apache.james.mailbox.model.MailboxACL;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.UidValidity;
import org.apache.james.mailbox.model.search.MailboxQuery;
import org.apache.james.mailbox.model.search.Wildcard;
import org.apache.james.mailbox.postgres.PostgresMailboxId;
import org.apache.james.mailbox.postgres.mail.PostgresACLUpsertException;
import org.apache.james.mailbox.postgres.mail.PostgresMailbox;
import org.apache.james.mailbox.store.MailboxExpressionBackwardCompatibility;
import org.jooq.Condition;
import org.jooq.Param;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultDataType;
import org.jooq.postgres.extensions.types.Hstore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableMap;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class PostgresMailboxDAO {
    private static final Logger LOGGER = LoggerFactory.getLogger(PostgresMailboxDAO.class);
    private static final Function<MailboxACL, Hstore> MAILBOX_ACL_TO_HSTORE_FUNCTION = acl -> Hstore.hstore(acl.getEntries()
        .entrySet()
        .stream()
        .collect(Collectors.toMap(
            entry -> entry.getKey().serialize(),
            entry -> entry.getValue().serialize())));

    private static final Function<Hstore, MailboxACL> HSTORE_TO_MAILBOX_ACL_FUNCTION = hstore -> new MailboxACL(hstore.data()
        .entrySet()
        .stream()
        .map(entry -> deserializeMailboxACLEntry(entry.getKey(), entry.getValue()))
        .filter(Optional::isPresent)
        .map(Optional::get)
        .collect(ImmutableMap.toImmutableMap(Map.Entry::getKey, Map.Entry::getValue)));

    private static final Function<Record, Mailbox> RECORD_TO_MAILBOX_FUNCTION = record -> {
        Mailbox mailbox = new Mailbox(new MailboxPath(record.get(MAILBOX_NAMESPACE), Username.of(record.get(USER_NAME)), record.get(MAILBOX_NAME)),
            UidValidity.of(record.get(MAILBOX_UID_VALIDITY)), PostgresMailboxId.of(record.get(MAILBOX_ID)));
        mailbox.setACL(HSTORE_TO_MAILBOX_ACL_FUNCTION.apply(Hstore.hstore(record.get(MAILBOX_ACL, LinkedHashMap.class))));
        return mailbox;
    };

    private static final Function<Record, PostgresMailbox> RECORD_TO_POSTGRES_MAILBOX_FUNCTION = record -> new PostgresMailbox(RECORD_TO_MAILBOX_FUNCTION.apply(record),
        Optional.ofNullable(record.get(MAILBOX_HIGHEST_MODSEQ)).map(ModSeq::of).orElse(ModSeq.initialHighestModSeq()),
        Optional.ofNullable(record.get(MAILBOX_LAST_UID)).map(MessageUid::of).orElse(null));


    private static Optional<Map.Entry<MailboxACL.EntryKey, MailboxACL.Rfc4314Rights>> deserializeMailboxACLEntry(String key, String value) {
        try {
            MailboxACL.EntryKey entryKey = MailboxACL.EntryKey.deserialize(key);
            MailboxACL.Rfc4314Rights rfc4314Rights = MailboxACL.Rfc4314Rights.deserialize(value);
            return Optional.of(Map.entry(entryKey, rfc4314Rights));
        } catch (UnsupportedRightException e) {
            LOGGER.error("Error while deserializing mailbox ACL", e);
            return Optional.empty();
        }
    }

    private final PostgresExecutor postgresExecutor;

    public PostgresMailboxDAO(PostgresExecutor postgresExecutor) {
        this.postgresExecutor = postgresExecutor;
    }

    public Mono<Mailbox> create(MailboxPath mailboxPath, UidValidity uidValidity) {
        PostgresMailboxId mailboxId = PostgresMailboxId.generate();

        return postgresExecutor.executeRow(dslContext ->
                Mono.from(dslContext.insertInto(TABLE_NAME, MAILBOX_ID, MAILBOX_NAME, USER_NAME, MAILBOX_NAMESPACE, MAILBOX_UID_VALIDITY)
                    .values(mailboxId.asUuid(), mailboxPath.getName(), mailboxPath.getUser().asString(), mailboxPath.getNamespace(), uidValidity.asLong())
                    .onConflictOnConstraint(MAILBOX_NAME_USER_NAME_NAMESPACE_UNIQUE_CONSTRAINT)
                    .doNothing()
                    .returning(MAILBOX_ID)))
            .map(record -> new Mailbox(mailboxPath, uidValidity, PostgresMailboxId.of(record.get(MAILBOX_ID))))
            .switchIfEmpty(Mono.error(new MailboxExistsException(mailboxPath.getName())));
    }

    public Mono<MailboxId> rename(Mailbox mailbox) {
        Preconditions.checkNotNull(mailbox.getMailboxId(), "A mailbox we want to rename should have a defined mailboxId");

        return findMailboxByPath(mailbox.generateAssociatedPath())
            .flatMap(m -> Mono.error(new MailboxExistsException(mailbox.getName())))
            .then(update(mailbox));
    }

    private Mono<MailboxId> update(Mailbox mailbox) {
        return postgresExecutor.executeRow(dslContext -> Mono.from(dslContext.update(TABLE_NAME)
                .set(MAILBOX_NAME, mailbox.getName())
                .set(USER_NAME, mailbox.getUser().asString())
                .set(MAILBOX_NAMESPACE, mailbox.getNamespace())
                .where(MAILBOX_ID.eq(((PostgresMailboxId) mailbox.getMailboxId()).asUuid()))
                .returning(MAILBOX_ID)))
            .map(record -> mailbox.getMailboxId())
            .switchIfEmpty(Mono.error(new MailboxNotFoundException(mailbox.getMailboxId())));
    }

    public Mono<Void> upsertACL(MailboxId mailboxId, MailboxACL acl, Long currentAclVersion) {
        return postgresExecutor.executeReturnAffectedRowsCount(dslContext -> Mono.from(dslContext.update(TABLE_NAME)
                .set(MAILBOX_ACL, MAILBOX_ACL_TO_HSTORE_FUNCTION.apply(acl))
                .set(MAILBOX_ACL_VERSION, currentAclVersion + 1)
                .where(MAILBOX_ID.eq(((PostgresMailboxId) mailboxId).asUuid()))
                .and(MAILBOX_ACL_VERSION.eq(currentAclVersion))))
            .filter(count -> count > 0)
            .switchIfEmpty(Mono.error(new PostgresACLUpsertException("Upsert mailbox acl failed with mailboxId " + mailboxId.serialize())))
            .then();
    }

    public Mono<Void> upsertACL(MailboxId mailboxId, MailboxACL acl) {
        return postgresExecutor.executeReturnAffectedRowsCount(dslContext -> Mono.from(dslContext.update(TABLE_NAME)
                .set(MAILBOX_ACL, MAILBOX_ACL_TO_HSTORE_FUNCTION.apply(acl))
                .set(DSL.field(MAILBOX_ACL_VERSION.getName()), (Object) DSL.field(MAILBOX_ACL_VERSION.getName() + " + 1"))
                .where(MAILBOX_ID.eq(((PostgresMailboxId) mailboxId).asUuid()))))
            .filter(count -> count > 0)
            .switchIfEmpty(Mono.error(new RuntimeException("Upsert mailbox acl failed with mailboxId " + mailboxId.serialize())))
            .then();
    }

    public Mono<Pair<MailboxACL, Long>> getACL(MailboxId mailboxId) {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.select(MAILBOX_ACL, MAILBOX_ACL_VERSION)
                .from(TABLE_NAME)
                .where(MAILBOX_ID.eq(((PostgresMailboxId) mailboxId).asUuid()))))
            .map(record -> Pair.of(Optional.ofNullable(record.get(MAILBOX_ACL)).map(HSTORE_TO_MAILBOX_ACL_FUNCTION).orElse(new MailboxACL()), record.get(MAILBOX_ACL_VERSION)));
    }

    public Flux<PostgresMailbox> findMailboxesByUsername(Username userName) {
        return findMailboxesByACLKey(MailboxACL.EntryKey.createUserEntryKey(userName));
    }

    public Flux<PostgresMailbox> findMailboxesByACLKey(MailboxACL.EntryKey entryKey) {
        Param<String> aclKeyParam = DSL.val(entryKey.serialize());
        return postgresExecutor.executeRows(dslContext -> Flux.from(dslContext.select(MAILBOX_ID,
                    MAILBOX_NAME,
                    MAILBOX_UID_VALIDITY,
                    USER_NAME,
                    MAILBOX_NAMESPACE,
                    MAILBOX_LAST_UID,
                    MAILBOX_HIGHEST_MODSEQ,
                    DSL.field(MAILBOX_ACL.getName(), DefaultDataType.getDefaultDataType("hstore")).as(MAILBOX_ACL)
                ).from(TABLE_NAME)
                .where(DSL.condition("defined({0}, {1})", MAILBOX_ACL, aclKeyParam))), PostgresExecutor.EAGER_FETCH)
            .map(RECORD_TO_POSTGRES_MAILBOX_FUNCTION);
    }

    public Mono<Void> delete(MailboxId mailboxId) {
        return postgresExecutor.executeVoid(dslContext -> Mono.from(dslContext.deleteFrom(TABLE_NAME)
            .where(MAILBOX_ID.eq(((PostgresMailboxId) mailboxId).asUuid()))));
    }

    public Mono<PostgresMailbox> findMailboxByPath(MailboxPath mailboxPath) {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.selectFrom(TABLE_NAME)
            .where(MAILBOX_NAME.eq(mailboxPath.getName())
                .and(USER_NAME.eq(mailboxPath.getUser().asString()))
                .and(MAILBOX_NAMESPACE.eq(mailboxPath.getNamespace())))))
            .map(RECORD_TO_POSTGRES_MAILBOX_FUNCTION);
    }

    public Mono<PostgresMailbox> findMailboxById(MailboxId id) {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.selectFrom(TABLE_NAME)
            .where(MAILBOX_ID.eq(((PostgresMailboxId) id).asUuid()))))
            .map(RECORD_TO_POSTGRES_MAILBOX_FUNCTION)
            .switchIfEmpty(Mono.error(new MailboxNotFoundException(id)));
    }

    public Flux<PostgresMailbox> findMailboxByIds(List<PostgresMailboxId> mailboxIds) {
        return postgresExecutor.executeRows(dsl -> Flux.from(dsl.selectFrom(TABLE_NAME)
                .where(MAILBOX_ID.in(mailboxIds.stream().map(PostgresMailboxId::asUuid).toList()))))
            .map(RECORD_TO_POSTGRES_MAILBOX_FUNCTION);
    }

    public Flux<PostgresMailbox> findMailboxWithPathLike(MailboxQuery.UserBound query) {
        String pathLike = MailboxExpressionBackwardCompatibility.getPathLike(query);
        Function<MailboxQuery.UserBound, Condition> getQueryCondition = mailboxQuery -> {
            Condition baseCondition = USER_NAME.eq(mailboxQuery.getFixedUser().asString())
                .and(MAILBOX_NAMESPACE.eq(mailboxQuery.getFixedNamespace()));

            if (Wildcard.INSTANCE.equals(mailboxQuery.getMailboxNameExpression())) {
                return baseCondition;
            }
            return baseCondition.and(MAILBOX_NAME.like(pathLike));
        };

        return postgresExecutor.executeRows(dsl -> Flux.from(dsl.selectFrom(TABLE_NAME)
                .where(getQueryCondition.apply(query))), PostgresExecutor.EAGER_FETCH)
            .map(RECORD_TO_POSTGRES_MAILBOX_FUNCTION)
            .filter(query::matches);
    }

    public Mono<Long> countMailboxes(String namespace, Username user) {
        return postgresExecutor.executeCount(dsl -> Mono.from(dsl.selectCount()
                .from(TABLE_NAME)
                .where(USER_NAME.eq(user.asString())
                    .and(MAILBOX_NAMESPACE.eq(namespace)))))
            .map(Integer::longValue);
    }

    public Mono<Boolean> hasChildren(Mailbox mailbox, char delimiter) {
        return postgresExecutor.executeExists(dsl -> dsl.selectOne().from(TABLE_NAME)
            .where(MAILBOX_NAME.startsWith(mailbox.getName() + delimiter)
                .and(USER_NAME.eq(mailbox.getUser().asString()))
                .and(MAILBOX_NAMESPACE.eq(mailbox.getNamespace()))));
    }

    public Flux<PostgresMailbox> getAll() {
        return postgresExecutor.executeRowsPaginated((dsl, lastRecord) -> dsl.selectFrom(TABLE_NAME)
                .where(lastRecord.map(record -> MAILBOX_ID.greaterThan(record.get(MAILBOX_ID))).orElseGet(DSL::noCondition))
                .orderBy(MAILBOX_ID))
            .map(RECORD_TO_POSTGRES_MAILBOX_FUNCTION);
    }

    private UUID asUUID(MailboxId mailboxId) {
        return ((PostgresMailboxId) mailboxId).asUuid();
    }

    public Mono<MessageUid> findLastUidByMailboxId(MailboxId mailboxId) {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.select(MAILBOX_LAST_UID)
                .from(TABLE_NAME)
                .where(MAILBOX_ID.eq(asUUID(mailboxId)))))
            .flatMap(record -> Mono.justOrEmpty(record.get(MAILBOX_LAST_UID)))
            .map(MessageUid::of);
    }

    public Mono<MessageUid> incrementAndGetLastUid(MailboxId mailboxId, int count) {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.update(TABLE_NAME)
                .set(MAILBOX_LAST_UID, coalesce(MAILBOX_LAST_UID, 0L).add(count))
                .where(MAILBOX_ID.eq(asUUID(mailboxId)))
                .returning(MAILBOX_LAST_UID)))
            .map(record -> record.get(MAILBOX_LAST_UID))
            .map(MessageUid::of);
    }


    public Mono<ModSeq> findHighestModSeqByMailboxId(MailboxId mailboxId) {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.select(MAILBOX_HIGHEST_MODSEQ)
                .from(TABLE_NAME)
                .where(MAILBOX_ID.eq(asUUID(mailboxId)))))
            .flatMap(record -> Mono.justOrEmpty(record.get(MAILBOX_HIGHEST_MODSEQ)))
            .map(ModSeq::of);
    }

    public Mono<ModSeq> incrementAndGetModSeq(MailboxId mailboxId) {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.update(TABLE_NAME)
                .set(MAILBOX_HIGHEST_MODSEQ, coalesce(MAILBOX_HIGHEST_MODSEQ, ModSeq.initialHighestModSeq().asLong()).add(1))
                .where(MAILBOX_ID.eq(asUUID(mailboxId)))
                .returning(MAILBOX_HIGHEST_MODSEQ)))
            .map(record -> record.get(MAILBOX_HIGHEST_MODSEQ))
            .map(ModSeq::of);
    }

    public Mono<Pair<MessageUid, ModSeq>> incrementAndGetLastUidAndModSeq(MailboxId mailboxId) {
        int increment = 1;
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.update(TABLE_NAME)
                .set(MAILBOX_LAST_UID, coalesce(MAILBOX_LAST_UID, 0L).add(increment))
                .set(MAILBOX_HIGHEST_MODSEQ, coalesce(MAILBOX_HIGHEST_MODSEQ, ModSeq.initialHighestModSeq().asLong()).add(increment))
                .where(MAILBOX_ID.eq(asUUID(mailboxId)))
                .returning(MAILBOX_LAST_UID, MAILBOX_HIGHEST_MODSEQ)))
            .map(record -> Pair.of(MessageUid.of(record.get(MAILBOX_LAST_UID)), ModSeq.of(record.get(MAILBOX_HIGHEST_MODSEQ))));
    }

}
