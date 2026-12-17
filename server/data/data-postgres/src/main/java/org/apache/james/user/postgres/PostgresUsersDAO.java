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
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.HASHED_PASSWORD;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.TABLE;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.TABLE_NAME;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.USERNAME;
import static org.apache.james.user.postgres.PostgresUserDataDefinition.PostgresUserTable.USERNAME_PRIMARY_KEY;
import static org.jooq.impl.DSL.count;

import java.util.Iterator;
import java.util.Optional;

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
import org.jooq.impl.DSL;

import com.google.common.base.Preconditions;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class PostgresUsersDAO implements UsersDAO {
    /**
     * Delegations are stored on the row of the delegator, upserted when missing: for a user of another repository
     * (LDAP), or one deleted meanwhile. Such a row has no password: it is not an account.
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
        // The removed user must not stay authorized on its delegators accounts: a re-created account would inherit it
        Condition rowsToLock = USERNAME.eq(name.asString()).or(AUTHORIZED_USERS.contains(new String[]{name.asString()}));
        // Rows are locked by username first: two removals locking each other's rows in opposite orders would deadlock
        boolean executed = postgresExecutor.executeTransaction(dslContext -> Flux.from(dslContext.select(USERNAME)
                    .from(TABLE_NAME)
                    .where(rowsToLock)
                    .orderBy(USERNAME)
                    .forUpdate())
                .then(Mono.from(dslContext.update(TABLE_NAME)
                    .set(DSL.field(AUTHORIZED_USERS.getName()), (Object) DSL.field("array_remove(" + AUTHORIZED_USERS.getName() + ", ?)", name.asString()))
                    .where(AUTHORIZED_USERS.contains(new String[]{name.asString()}))))
                .then(Mono.from(dslContext.deleteFrom(TABLE_NAME)
                    .where(USERNAME.eq(name.asString()))
                    .returning(USERNAME)))
                .hasElement())
            .block();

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

        postgresExecutor.executeRow(dslContext -> Mono.from(dslContext.insertInto(TABLE_NAME, USERNAME, HASHED_PASSWORD, ALGORITHM)
                .values(user.getUserName().asString(), user.getHashedPassword(), user.getHashAlgorithm().asString())
                .onConflictOnConstraint(USERNAME_PRIMARY_KEY)
                // A row without password only holds the users authorized while it was not an account (see IS_ACCOUNT):
                // the account takes it over without them, as removeUser does: a new account must not grant access to anybody.
                .doUpdate()
                .set(HASHED_PASSWORD, user.getHashedPassword())
                .set(ALGORITHM, user.getHashAlgorithm().asString())
                .set(AUTHORIZED_USERS, (String[]) null)
                .where(DSL.field(TABLE.getName() + "." + HASHED_PASSWORD.getName()).isNull())
                .returning(USERNAME)))
            .switchIfEmpty(Mono.error(new AlreadyExistInUsersRepositoryException("User with username " + username + " already exist!")))
            .block();
    }

    /**
     * A delegation is stored once, in the authorized users of the delegator: delegated users are read from it, see
     * {@link #getDelegatedToUsers(Username)}. Each change of a delegation thus updates a single row.
     */
    public Mono<Void> addAuthorizedUser(Username baseUser, Username userWithAccess) {
        String fullAuthorizedUsersColumnName = TABLE.getName() + "." + AUTHORIZED_USERS.getName();
        return postgresExecutor.executeVoid(dslContext -> Mono.from(dslContext.insertInto(TABLE_NAME)
            .set(USERNAME, baseUser.asString())
            .set(AUTHORIZED_USERS, DSL.array(userWithAccess.asString()))
            .onConflict(USERNAME)
            .doUpdate()
            .set(DSL.field(AUTHORIZED_USERS.getName()),
                (Object) DSL.field("array_append(coalesce(" + fullAuthorizedUsersColumnName + ", array[]::varchar[]), ?)",
                    userWithAccess.asString()))
            .where(DSL.field(fullAuthorizedUsersColumnName).isNull()
                .or(DSL.field(fullAuthorizedUsersColumnName).notContains(new String[]{userWithAccess.asString()})))));
    }

    public Mono<Void> removeAuthorizedUser(Username baseUser, Username userWithAccess) {
        return postgresExecutor.executeVoid(dslContext -> Mono.from(dslContext.update(TABLE_NAME)
            .set(DSL.field(AUTHORIZED_USERS.getName()),
                (Object) DSL.field("array_remove(" + AUTHORIZED_USERS.getName() + ", ?)", userWithAccess.asString()))
            .where(USERNAME.eq(baseUser.asString()))
            .and(AUTHORIZED_USERS.isNotNull())));
    }

    public Mono<Void> removeDelegatedToUser(Username baseUser, Username delegatedToUser) {
        return removeAuthorizedUser(delegatedToUser, baseUser);
    }

    public Mono<Void> removeAllAuthorizedUsers(Username baseUser) {
        return postgresExecutor.executeVoid(dslContext -> Mono.from(dslContext.update(TABLE_NAME)
            .set(AUTHORIZED_USERS, (String[]) null)
            .where(USERNAME.eq(baseUser.asString()))));
    }

    public Flux<Username> getAuthorizedUsers(Username name) {
        return postgresExecutor.executeRow(dslContext -> Mono.from(dslContext.select(AUTHORIZED_USERS)
                .from(TABLE_NAME)
                .where(USERNAME.eq(name.asString()))))
            .flatMapMany(record -> Optional.ofNullable(record.get(AUTHORIZED_USERS))
                .map(Flux::fromArray).orElse(Flux.empty()))
            .map(Username::of);
    }

    /**
     * The users who authorized this one, read with the GIN index on authorized users.
     */
    public Flux<Username> getDelegatedToUsers(Username name) {
        return postgresExecutor.executeRows(dslContext -> Flux.from(dslContext.select(USERNAME)
                .from(TABLE_NAME)
                .where(AUTHORIZED_USERS.contains(new String[]{name.asString()}))))
            .map(record -> Username.of(record.get(USERNAME)));
    }
}
