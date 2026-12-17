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

package org.apache.james.user.postgres;

import static org.apache.james.backends.postgres.utils.PostgresExecutor.DEFAULT_INJECT;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.ALGORITHM;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.AUTHORIZED_USERS;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.DELEGATED_USERS;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.HASHED_PASSWORD;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.TABLE;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.TABLE_NAME;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.USERNAME;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.USERNAME_PRIMARY_KEY;
import static org.jooq.impl.DSL.count;

import java.util.Comparator;
import java.util.Iterator;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.apache.james.backends.postgres.utils.PostgresExecutor;
import org.apache.james.core.Domain;
import org.apache.james.core.Username;
import org.apache.james.user.api.AlreadyExistInUsersRepositoryException;
import org.apache.james.user.api.UsersRepositoryException;
import org.apache.james.user.api.model.User;
import org.apache.james.user.lib.UsersDAO;
import org.apache.james.user.lib.model.Algorithm;
import org.apache.james.user.lib.model.DefaultUser;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertOnConflictConditionStep;
import org.jooq.Record;
import org.jooq.RowCountQuery;
import org.jooq.UpdateConditionStep;
import org.jooq.impl.DSL;
import org.reactivestreams.Publisher;

import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class PostgresUsersDAO implements UsersDAO {
    /**
     * Delegations are stored on the rows of both users, upserted when missing: for a user of another repository (LDAP),
     * or one deleted meanwhile. Such a row has no password: it is not an account.
     */
    private static final Condition IS_ACCOUNT = HASHED_PASSWORD.isNotNull();

    private final PostgresExecutor postgresExecutor;
    private final Algorithm algorithm;
    private final Algorithm.HashingMode fallbackHashingMode;

    @Inject
    public PostgresUsersDAO(@Named(DEFAULT_INJECT) PostgresExecutor postgresExecutor,
                            PostgresUsersRepositoryConfiguration postgresUsersRepositoryConfiguration) {
        this.postgresExecutor = postgresExecutor;
        this.algorithm = postgresUsersRepositoryConfiguration.getPreferredAlgorithm();
        this.fallbackHashingMode = postgresUsersRepositoryConfiguration.getFallbackHashingMode();
    }

    @Override
    public Optional<? extends User> getUserByName(Username name) {
        return getUserByNameReactive(name).blockOptional();
    }

    @Override
    public Optional<Algorithm> passwordAlgorithm() {
        return Optional.of(algorithm.forNewDigests());
    }

    private Mono<DefaultUser> getUserByNameReactive(Username name) {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.selectFrom(TABLE_NAME)
                .where(USERNAME.eq(name.asString()))
                .and(IS_ACCOUNT)))
            .map(record -> new DefaultUser(name, record.get(HASHED_PASSWORD),
                Algorithm.of(record.get(ALGORITHM), fallbackHashingMode), algorithm));
    }

    @Override
    public void updateUser(User user) throws UsersRepositoryException {
        Preconditions.checkArgument(user instanceof DefaultUser);
        DefaultUser defaultUser = (DefaultUser) user;

        boolean executed = postgresExecutor.executeRow(dslContext -> Mono.from(dslContext.update(TABLE_NAME)
                .set(HASHED_PASSWORD, defaultUser.getHashedPassword())
                .set(ALGORITHM, defaultUser.getHashAlgorithm().asString())
                .where(USERNAME.eq(user.getUserName().asString()))
                // A row holding only delegations is not an account: setting its password would grant its authorized
                // users access to a new account, see addUser
                .and(IS_ACCOUNT)
                .returning(USERNAME)))
            .map(record -> record.get(USERNAME))
            .blockOptional()
            .isPresent();

        if (!executed) {
            throw new UsersRepositoryException("Unable to update user");
        }
    }

    @Override
    public void removeUser(Username name) throws UsersRepositoryException {
        // The reverse delegation index is stored on the user row: clean delegations before dropping it, otherwise the
        // removed user would stay authorized on its delegators accounts, and a re-created account would inherit it.
        removeDelegations(name).block();

        boolean executed = postgresExecutor.executeRow(dslContext -> Mono.from(dslContext.deleteFrom(TABLE_NAME)
                .where(USERNAME.eq(name.asString()))
                .returning(USERNAME)))
            .map(record -> record.get(USERNAME))
            .blockOptional()
            .isPresent();

        if (!executed) {
            throw new UsersRepositoryException("Unable to update user");
        }
    }

    @Override
    public boolean contains(Username name) {
        return containsReactive(name).block();
    }

    @Override
    public Mono<Boolean> containsReactive(Username name) {
        return postgresExecutor.executeExists(dsl -> dsl.selectOne().from(TABLE_NAME).where(USERNAME.eq(name.asString())).and(IS_ACCOUNT));
    }

    @Override
    public int countUsers() {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.select(count()).from(TABLE_NAME).where(IS_ACCOUNT)))
            .map(record -> record.get(0, Integer.class))
            .block();
    }

    @Override
    public Iterator<Username> list() throws UsersRepositoryException {
        return listReactive()
            .toIterable()
            .iterator();
    }

    @Override
    public Flux<Username> listReactive() {
        return listUsernames(DSL.noCondition());
    }

    @Override
    public Flux<Username> listUsersOfADomainReactive(Domain domain, boolean supportsVirtualHosting) {
        if (!supportsVirtualHosting) {
            return listReactive();
        }
        return listUsernames(USERNAME.endsWith("@" + domain.asString()))
            .filter(username -> username.getDomainPart().map(domain::equals).orElse(false));
    }

    private Flux<Username> listUsernames(Condition condition) {
        return postgresExecutor.executeRowsPaginated((dslContext, lastRecord) -> dslContext.select(USERNAME)
                .from(TABLE_NAME)
                .where(condition)
                .and(IS_ACCOUNT)
                .and(lastRecord.map(record -> USERNAME.greaterThan(record.get(USERNAME))).orElseGet(DSL::noCondition))
                .orderBy(USERNAME))
            .map(record -> Username.of(record.get(USERNAME)));
    }

    @Override
    public void addUser(Username username, String password) {
        DefaultUser user = new DefaultUser(username, algorithm, algorithm);
        user.setPassword(password);

        // A row without password only holds delegations (see IS_ACCOUNT): the account takes it over. Its authorized
        // users are dropped, on both rows, as removeUser does: a new account must not grant access to anybody.
        // Its delegated users are kept: the delegators rows are the source of truth of these grants.
        getAuthorizedUsers(username)
            .collect(ImmutableList.toImmutableList())
            // Only the users read are dropped: one added since, after this read, keeps both its entries
            .flatMap(authorizedUsers -> inTransaction(dslContext -> inRowOrder(Stream.concat(
                    Stream.of(new RowUpdate(username, Mono.from(createQueryTakeOverRow(dslContext, user, authorizedUsers))
                        // The row is an account: the transaction rolls back, delegations included
                        .filter(updatedRows -> updatedRows > 0)
                        .switchIfEmpty(Mono.error(new AlreadyExistInUsersRepositoryException("User with username " + username + " already exist!"))))),
                    authorizedUsers.stream()
                        .map(authorizedUser -> new RowUpdate(authorizedUser, createQueryRemoveUserFromList(dslContext, DELEGATED_USERS, authorizedUser, username))))
                .toArray(RowUpdate[]::new))))
            .block();
    }

    private RowCountQuery createQueryTakeOverRow(DSLContext dslContext, DefaultUser user, ImmutableList<Username> authorizedUsers) {
        String fullAuthorizedUsersColumnName = TABLE.getName() + "." + AUTHORIZED_USERS.getName();
        String authorizedUsersLeft = fullAuthorizedUsersColumnName;
        for (int i = 0; i < authorizedUsers.size(); i++) {
            authorizedUsersLeft = "array_remove(" + authorizedUsersLeft + ", ?)";
        }

        return dslContext.insertInto(TABLE_NAME, USERNAME, HASHED_PASSWORD, ALGORITHM)
            .values(user.getUserName().asString(), user.getHashedPassword(), user.getHashAlgorithm().asString())
            .onConflictOnConstraint(USERNAME_PRIMARY_KEY)
            .doUpdate()
            .set(HASHED_PASSWORD, user.getHashedPassword())
            .set(ALGORITHM, user.getHashAlgorithm().asString())
            .set(DSL.field(AUTHORIZED_USERS.getName()),
                (Object) DSL.field(authorizedUsersLeft, authorizedUsers.stream().map(Username::asString).toArray()))
            .where(DSL.field(TABLE.getName() + "." + HASHED_PASSWORD.getName()).isNull());
    }

    public Mono<Void> addAuthorizedUser(Username baseUser, Username userWithAccess, boolean targetUserExists) {
        return inTransaction(dslContext -> {
            RowUpdate addToAuthorizedUsers = new RowUpdate(baseUser, createQueryAddUserToList(dslContext, AUTHORIZED_USERS, baseUser, userWithAccess));
            if (targetUserExists) {
                return inRowOrder(addToAuthorizedUsers,
                    new RowUpdate(userWithAccess, createQueryAddUserToList(dslContext, DELEGATED_USERS, userWithAccess, baseUser)));
            }
            return inRowOrder(addToAuthorizedUsers);
        });
    }

    private InsertOnConflictConditionStep<Record> createQueryAddUserToList(DSLContext dslContext, Field<String[]> field, Username baseUser, Username targetUser) {
        String fullAuthorizedUsersColumnName = TABLE.getName() + "." + field.getName();
        return dslContext.insertInto(TABLE_NAME)
            .set(USERNAME, baseUser.asString())
            .set(field, DSL.array(targetUser.asString()))
            .onConflict(USERNAME)
            .doUpdate()
            .set(DSL.field(field.getName()),
                (Object) DSL.field("array_append(coalesce(" + fullAuthorizedUsersColumnName + ", array[]::varchar[]), ?)",
                    targetUser.asString()))
            .where(DSL.field(fullAuthorizedUsersColumnName).isNull()
                .or(DSL.field(fullAuthorizedUsersColumnName).notContains(new String[]{targetUser.asString()})));
    }

    public Mono<Void> removeAuthorizedUser(Username baseUser, Username userWithAccess) {
        return inTransaction(dslContext -> inRowOrder(
            new RowUpdate(baseUser, createQueryRemoveUserFromList(dslContext, AUTHORIZED_USERS, baseUser, userWithAccess)),
            new RowUpdate(userWithAccess, createQueryRemoveUserFromList(dslContext, DELEGATED_USERS, userWithAccess, baseUser))));
    }

    public Mono<Void> removeDelegatedToUser(Username baseUser, Username delegatedToUser) {
        return inTransaction(dslContext -> inRowOrder(
            new RowUpdate(baseUser, createQueryRemoveUserFromList(dslContext, DELEGATED_USERS, baseUser, delegatedToUser)),
            new RowUpdate(delegatedToUser, createQueryRemoveUserFromList(dslContext, AUTHORIZED_USERS, delegatedToUser, baseUser))));
    }

    private Mono<Void> inTransaction(Function<DSLContext, Mono<Void>> statements) {
        return postgresExecutor.executeTransaction(dslContext -> statements.apply(dslContext)
                .thenReturn(true))
            .then();
    }

    /**
     * An update of the row of a user: it locks that row until the end of the transaction.
     */
    private record RowUpdate(Username row, Publisher<?> statement) {
    }

    /**
     * Transactions lock the rows they update in the same order, by username: otherwise two of them updating the same
     * two rows in opposite orders (eg ALICE delegating to BOB while BOB delegates to ALICE) deadlock, one is aborted.
     */
    private static Mono<Void> inRowOrder(RowUpdate... updates) {
        return Flux.fromStream(Stream.of(updates)
                .sorted(Comparator.comparing(update -> update.row().asString())))
            .concatMap(update -> Mono.from(update.statement()))
            .then();
    }

    private UpdateConditionStep<Record> createQueryRemoveUserFromList(DSLContext dslContext, Field<String[]> field, Username baseUser, Username targetUser) {
        return dslContext.update(TABLE_NAME)
            .set(DSL.field(field.getName()),
                (Object) DSL.field("array_remove(" + field.getName() + ", ?)",
                    targetUser.asString()))
            .where(USERNAME.eq(baseUser.asString()))
            .and(DSL.field(field.getName()).isNotNull());
    }

    private Mono<Void> removeDelegations(Username name) {
        return getDelegatedToUsers(name)
            .concatMap(delegator -> removeAuthorizedUser(delegator, name))
            .then(removeAllAuthorizedUsers(name));
    }

    public Mono<Void> removeAllAuthorizedUsers(Username baseUser) {
        return getAuthorizedUsers(baseUser)
            .collect(ImmutableList.toImmutableList())
            // Only the users read are removed: one added since, after this read, keeps both its entries
            .flatMap(usernames -> inTransaction(dslContext -> inRowOrder(usernames.stream()
                .flatMap(username -> Stream.of(
                    new RowUpdate(username, createQueryRemoveUserFromList(dslContext, DELEGATED_USERS, username, baseUser)),
                    new RowUpdate(baseUser, createQueryRemoveUserFromList(dslContext, AUTHORIZED_USERS, baseUser, username))))
                .toArray(RowUpdate[]::new))));
    }

    public Flux<Username> getAuthorizedUsers(Username name) {
        return getUsersFromList(AUTHORIZED_USERS, name);
    }

    public Flux<Username> getDelegatedToUsers(Username name) {
        return getUsersFromList(DELEGATED_USERS, name);
    }

    public Flux<Username> getUsersFromList(Field<String[]> field, Username name) {
        return postgresExecutor.executeRow(dslContext -> Mono.from(dslContext.select(field)
                .from(TABLE_NAME)
                .where(USERNAME.eq(name.asString()))))
            .flatMapMany(record -> Optional.ofNullable(record.get(field))
                .map(Flux::fromArray).orElse(Flux.empty()))
            .map(Username::of);
    }
}
