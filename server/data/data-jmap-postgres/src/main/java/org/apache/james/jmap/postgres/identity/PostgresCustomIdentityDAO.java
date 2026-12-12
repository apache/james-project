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

package org.apache.james.jmap.postgres.identity;

import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.BCC;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.EMAIL;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.HTML_SIGNATURE;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.ID;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.MAY_DELETE;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.NAME;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.REPLY_TO;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.SORT_ORDER;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.TABLE_NAME;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.TEXT_SIGNATURE;
import static org.apache.james.jmap.postgres.identity.PostgresCustomIdentityDataDefinition.PostgresCustomIdentityTable.USERNAME;

import java.util.List;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.apache.james.backends.postgres.utils.PostgresExecutor;
import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.events.Event;
import org.apache.james.events.EventBus;
import org.apache.james.jmap.api.identity.AllCustomIdentitiesDeleted;
import org.apache.james.jmap.api.identity.CustomIdentityCreated;
import org.apache.james.jmap.api.identity.CustomIdentityDAO;
import org.apache.james.jmap.api.identity.CustomIdentityDeleted;
import org.apache.james.jmap.api.identity.CustomIdentityUpdated;
import org.apache.james.jmap.api.identity.IdentityCreationRequest;
import org.apache.james.jmap.api.identity.IdentityNotFoundException;
import org.apache.james.jmap.api.identity.IdentityUpdate;
import org.apache.james.jmap.api.model.AccountId;
import org.apache.james.jmap.api.model.EmailAddress;
import org.apache.james.jmap.api.model.Identity;
import org.apache.james.jmap.api.model.IdentityId;
import org.apache.james.jmap.change.AccountIdRegistrationKey;
import org.apache.james.util.lambdas.Throwing;
import org.jooq.JSON;
import org.jooq.Record;
import org.reactivestreams.Publisher;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scala.publisher.SMono;
import scala.Option;
import scala.collection.immutable.Set;
import scala.jdk.javaapi.CollectionConverters;
import scala.jdk.javaapi.OptionConverters;
import scala.runtime.BoxedUnit;

public class PostgresCustomIdentityDAO implements CustomIdentityDAO {
    static class Email {
        private final String name;
        private final String email;

        @JsonCreator
        public Email(@JsonProperty("name") String name,
                     @JsonProperty("email") String email) {
            this.name = name;
            this.email = email;
        }

        public String getName() {
            return name;
        }

        public String getEmail() {
            return email;
        }
    }

    private final PostgresExecutor.Factory executorFactory;
    private final EventBus eventBus;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Inject
    public PostgresCustomIdentityDAO(PostgresExecutor.Factory executorFactory,
                                     @Named("JMAP") EventBus eventBus) {
        this.executorFactory = executorFactory;
        this.eventBus = eventBus;
    }

    @Override
    public Publisher<Identity> save(Username user, IdentityCreationRequest creationRequest) {
        return save(user, IdentityId.generate(), creationRequest);
    }

    @Override
    public Publisher<Identity> save(Username user, IdentityId identityId, IdentityCreationRequest creationRequest) {
        final Identity identity = creationRequest.asIdentity(identityId);
        return upsertReturnMono(user, identity)
            .flatMap(saved -> eventBus.dispatch(
                new CustomIdentityCreated(Event.EventId.random(), user, saved),
                new AccountIdRegistrationKey(AccountId.fromUsername(user)))
                .thenReturn(saved));
    }

    @Override
    public Publisher<Identity> list(Username user) {
        return executorFactory.create(user.getDomainPart())
            .executeRows(dslContext -> Flux.from(dslContext.selectFrom(TABLE_NAME)
                .where(USERNAME.eq(user.asString()))))
            .map(Throwing.function(this::readRecord));
    }

    @Override
    public SMono<Identity> findByIdentityId(Username user, IdentityId identityId) {
        return SMono.fromPublisher(executorFactory.create(user.getDomainPart())
            .executeRow(dslContext -> Mono.from(dslContext.selectFrom(TABLE_NAME)
                .where(USERNAME.eq(user.asString()))
                .and(ID.eq(identityId.id()))))
            .map(Throwing.function(this::readRecord)));
    }

    @Override
    public Publisher<BoxedUnit> update(Username user, IdentityId identityId, IdentityUpdate identityUpdate) {
        return Mono.from(findByIdentityId(user, identityId))
            .switchIfEmpty(Mono.error(new IdentityNotFoundException(identityId)))
            .map(identityUpdate::update)
            .flatMap(updatedIdentity -> updateIfExists(user, updatedIdentity)
                .flatMap(saved -> eventBus.dispatch(
                    new CustomIdentityUpdated(Event.EventId.random(), user, saved),
                    new AccountIdRegistrationKey(AccountId.fromUsername(user)))
                    .thenReturn(BoxedUnit.UNIT)));
    }

    @Override
    public SMono<BoxedUnit> upsert(Username user, Identity patch) {
        return SMono.fromPublisher(upsertReturnMono(user, patch)
            .flatMap(saved -> eventBus.dispatch(
                new CustomIdentityUpdated(Event.EventId.random(), user, saved),
                new AccountIdRegistrationKey(AccountId.fromUsername(user)))
                .thenReturn(BoxedUnit.UNIT)));
    }

    private Mono<Identity> updateIfExists(Username user, Identity identity) {
        return executorFactory.create(user.getDomainPart())
            .executeReturnAffectedRowsCount(dslContext -> Mono.from(dslContext.update(TABLE_NAME)
                .set(NAME, identity.name())
                .set(EMAIL, identity.email().asString())
                .set(TEXT_SIGNATURE, identity.textSignature())
                .set(HTML_SIGNATURE, identity.htmlSignature())
                .set(MAY_DELETE, identity.mayDelete())
                .set(SORT_ORDER, identity.sortOrder())
                .set(REPLY_TO, convertToJooqJson(identity.replyTo()))
                .set(BCC, convertToJooqJson(identity.bcc()))
                .where(USERNAME.eq(user.asString()))
                .and(ID.eq(identity.id().id()))))
            .filter(updatedRows -> updatedRows > 0)
            .switchIfEmpty(Mono.error(() -> new IdentityNotFoundException(identity.id())))
            .thenReturn(identity);
    }

    private Mono<Identity> upsertReturnMono(Username user, Identity identity) {
        return executorFactory.create(user.getDomainPart())
            .executeVoid(dslContext -> Mono.from(dslContext.insertInto(TABLE_NAME)
                .set(USERNAME, user.asString())
                .set(ID, identity.id().id())
                .set(NAME, identity.name())
                .set(EMAIL, identity.email().asString())
                .set(TEXT_SIGNATURE, identity.textSignature())
                .set(HTML_SIGNATURE, identity.htmlSignature())
                .set(MAY_DELETE, identity.mayDelete())
                .set(SORT_ORDER, identity.sortOrder())
                .set(REPLY_TO, convertToJooqJson(identity.replyTo()))
                .set(BCC, convertToJooqJson(identity.bcc()))
                .onConflict(USERNAME, ID)
                .doUpdate()
                .set(NAME, identity.name())
                .set(EMAIL, identity.email().asString())
                .set(TEXT_SIGNATURE, identity.textSignature())
                .set(HTML_SIGNATURE, identity.htmlSignature())
                .set(MAY_DELETE, identity.mayDelete())
                .set(SORT_ORDER, identity.sortOrder())
                .set(REPLY_TO, convertToJooqJson(identity.replyTo()))
                .set(BCC, convertToJooqJson(identity.bcc()))))
            .thenReturn(identity);
    }

    @Override
    public Publisher<BoxedUnit> delete(Username username, Set<IdentityId> ids) {
        if (ids.isEmpty()) {
            return eventBus.dispatch(
                new CustomIdentityDeleted(Event.EventId.random(), username, ids),
                new AccountIdRegistrationKey(AccountId.fromUsername(username)))
                .thenReturn(BoxedUnit.UNIT);
        }
        return executorFactory.create(username.getDomainPart())
            .executeVoid(dslContext -> Mono.from(dslContext.deleteFrom(TABLE_NAME)
                .where(USERNAME.eq(username.asString()))
                .and(ID.in(CollectionConverters.asJavaCollection(ids).stream().map(IdentityId::id).collect(ImmutableList.toImmutableList())))))
            .then(eventBus.dispatch(
                new CustomIdentityDeleted(Event.EventId.random(), username, ids),
                new AccountIdRegistrationKey(AccountId.fromUsername(username))))
            .thenReturn(BoxedUnit.UNIT);
    }

    @Override
    public Publisher<BoxedUnit> delete(Username username) {
        return Flux.from(list(username))
            .map(Identity::id)
            .collectList()
            .flatMap(idList -> {
                Set<IdentityId> idSet = CollectionConverters.asScala(ImmutableSet.copyOf(idList)).toSet();
                return executorFactory.create(username.getDomainPart())
                    .executeVoid(dslContext -> Mono.from(dslContext.deleteFrom(TABLE_NAME)
                        .where(USERNAME.eq(username.asString()))))
                    .then(eventBus.dispatch(
                        new AllCustomIdentitiesDeleted(Event.EventId.random(), username, idSet),
                        new AccountIdRegistrationKey(AccountId.fromUsername(username))))
                    .thenReturn(BoxedUnit.UNIT);
            });
    }

    private Identity readRecord(Record record) throws Exception {
        return new Identity(new IdentityId(record.get(ID)),
            record.get(SORT_ORDER),
            record.get(NAME),
            new MailAddress(record.get(EMAIL)),
            convertToScala(record.get(REPLY_TO)),
            convertToScala(record.get(BCC)),
            record.get(TEXT_SIGNATURE),
            record.get(HTML_SIGNATURE),
            record.get(MAY_DELETE));
    }

    private Option<scala.collection.immutable.List<EmailAddress>> convertToScala(JSON json) {
        return OptionConverters.toScala(Optional.of(CollectionConverters.asScala(convertToObject(json.data())
                .stream()
                .map(Throwing.function(email -> EmailAddress.from(Optional.ofNullable(email.getName()), new MailAddress(email.getEmail()))))
                .iterator())
            .toList()));
    }

    private JSON convertToJooqJson(Option<scala.collection.immutable.List<EmailAddress>> maybeEmailAddresses) {
        return convertToJooqJson(OptionConverters.toJava(maybeEmailAddresses).map(emailAddresses ->
                CollectionConverters.asJavaCollection(emailAddresses).stream()
                    .map(emailAddress -> new Email(emailAddress.nameAsString(),
                        emailAddress.email().asString())).collect(ImmutableList.toImmutableList()))
            .orElse(ImmutableList.of()));
    }

    private JSON convertToJooqJson(List<Email> list) {
        try {
            return JSON.json(objectMapper.writeValueAsString(list));
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    private List<Email> convertToObject(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }
}
