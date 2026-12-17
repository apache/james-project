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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletableFuture;

import org.apache.james.backends.postgres.PostgresExtension;
import org.apache.james.core.Username;
import org.apache.james.user.api.DelegationStore;
import org.apache.james.user.api.DelegationStoreContract;
import org.apache.james.user.api.UsersRepositoryException;
import org.apache.james.user.lib.model.DefaultUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

public class PostgresDelegationStoreTest implements DelegationStoreContract {
    @RegisterExtension
    static PostgresExtension postgresExtension = PostgresExtension.withoutRowLevelSecurity(PostgresUserDataDefinition.MODULE);

    private PostgresUsersDAO postgresUsersDAO;
    private PostgresDelegationStore postgresDelegationStore;

    @BeforeEach
    void beforeEach() {
        postgresUsersDAO = new PostgresUsersDAO(postgresExtension.getDefaultPostgresExecutor(), PostgresUsersRepositoryConfiguration.DEFAULT);
        postgresDelegationStore = new PostgresDelegationStore(postgresUsersDAO, any -> Mono.just(true));
    }

    @Override
    public DelegationStore testee() {
        return postgresDelegationStore;
    }

    @Override
    public void addUser(Username username) {
        postgresUsersDAO.addUser(username, "password");
    }

    @Test
    void virtualUsersShouldNotBeListed() {
        postgresDelegationStore = new PostgresDelegationStore(postgresUsersDAO, any -> Mono.just(false));
        addUser(BOB);

        Mono.from(testee().addAuthorizedUser(ALICE).forUser(BOB)).block();

        assertThat(postgresUsersDAO.listReactive().collectList().block())
            .containsOnly(BOB);
    }

    @Test
    void removeUserShouldRemoveItFromItsDelegatorsAuthorizedUsers() throws Exception {
        addUser(ALICE);
        addUser(BOB);
        Mono.from(testee().addAuthorizedUser(BOB).forUser(ALICE)).block();

        postgresUsersDAO.removeUser(BOB);

        assertThat(Flux.from(testee().authorizedUsers(ALICE)).collectList().block())
            .isEmpty();
    }

    @Test
    void recreatedUserShouldNotInheritDelegationOfRemovedUser() throws Exception {
        addUser(ALICE);
        addUser(BOB);
        Mono.from(testee().addAuthorizedUser(BOB).forUser(ALICE)).block();

        postgresUsersDAO.removeUser(BOB);
        addUser(BOB);

        assertThat(Flux.from(testee().authorizedUsers(ALICE)).collectList().block())
            .isEmpty();
        assertThat(Flux.from(testee().delegatedUsers(BOB)).collectList().block())
            .isEmpty();
    }

    @Test
    void removeUserShouldRemoveItFromItsDelegateesDelegatedUsers() throws Exception {
        addUser(ALICE);
        addUser(BOB);
        Mono.from(testee().addAuthorizedUser(BOB).forUser(ALICE)).block();

        postgresUsersDAO.removeUser(ALICE);

        assertThat(Flux.from(testee().delegatedUsers(BOB)).collectList().block())
            .isEmpty();
    }

    @Test
    void removeAuthorizedUserShouldBeAtomic() {
        addUser(ALICE);
        addUser(BOB);
        Mono.from(testee().addAuthorizedUser(BOB).forUser(ALICE)).block();

        failUpdatesOfDelegatedUsers();
        try {
            assertThatThrownBy(() -> Mono.from(testee().removeAuthorizedUser(ALICE, BOB)).block());
        } finally {
            stopFailingUpdatesOfDelegatedUsers();
        }

        assertThat(Flux.from(testee().authorizedUsers(ALICE)).collectList().block())
            .containsOnly(BOB);
        assertThat(Flux.from(testee().delegatedUsers(BOB)).collectList().block())
            .containsOnly(ALICE);
    }

    @Test
    void aRowHoldingOnlyDelegationsShouldNotBeAnAccount() throws Exception {
        // ALICE was deleted once found to exist: her row is upserted to hold the delegation
        postgresDelegationStore = new PostgresDelegationStore(postgresUsersDAO, any -> Mono.just(true));
        addUser(BOB);
        Mono.from(testee().addAuthorizedUser(ALICE).forUser(BOB)).block();

        assertThat(postgresUsersDAO.contains(ALICE)).isFalse();
        assertThat(postgresUsersDAO.getUserByName(ALICE)).isEmpty();
        assertThat(postgresUsersDAO.listReactive().collectList().block()).containsOnly(BOB);
        assertThat(postgresUsersDAO.countUsers()).isEqualTo(1);
    }

    @Test
    void addUserShouldTakeOverARowHoldingOnlyDelegations() throws Exception {
        postgresDelegationStore = new PostgresDelegationStore(postgresUsersDAO, any -> Mono.just(true));
        addUser(BOB);
        Mono.from(testee().addAuthorizedUser(ALICE).forUser(BOB)).block();

        addUser(ALICE);

        assertThat(postgresUsersDAO.contains(ALICE)).isTrue();
        assertThat(postgresUsersDAO.getUserByName(ALICE).map(user -> user.verifyPassword("password"))).contains(true);
        assertThat(Flux.from(testee().delegatedUsers(ALICE)).collectList().block()).containsOnly(BOB);
        assertThatThrownBy(() -> addUser(ALICE)).hasMessageContaining("already exist");
    }

    @Test
    void addUserShouldNotInheritAuthorizedUsersOfARowHoldingOnlyDelegations() throws Exception {
        // ALICE was deleted once found to exist: her row is upserted to hold BOB's access to her account
        postgresDelegationStore = new PostgresDelegationStore(postgresUsersDAO, any -> Mono.just(true));
        addUser(BOB);
        Mono.from(testee().addAuthorizedUser(BOB).forUser(ALICE)).block();

        addUser(ALICE);

        assertThat(Flux.from(testee().authorizedUsers(ALICE)).collectList().block())
            .isEmpty();
        assertThat(Flux.from(testee().delegatedUsers(BOB)).collectList().block())
            .isEmpty();
    }

    @Test
    void addUserShouldNotDropDelegationsOfAnExistingAccount() throws Exception {
        addUser(BOB);
        addUser(ALICE);
        Mono.from(testee().addAuthorizedUser(BOB).forUser(ALICE)).block();

        assertThatThrownBy(() -> addUser(ALICE))
            .isInstanceOf(Exception.class);

        assertThat(Flux.from(testee().authorizedUsers(ALICE)).collectList().block())
            .containsOnly(BOB);
        assertThat(Flux.from(testee().delegatedUsers(BOB)).collectList().block())
            .containsOnly(ALICE);
    }

    @Test
    void updateUserShouldNotTurnARowHoldingOnlyDelegationsIntoAnAccount() throws Exception {
        // ALICE was read, then deleted and her row upserted to hold BOB's access to her account
        postgresDelegationStore = new PostgresDelegationStore(postgresUsersDAO, any -> Mono.just(true));
        addUser(BOB);
        Mono.from(testee().addAuthorizedUser(BOB).forUser(ALICE)).block();
        DefaultUser alice = new DefaultUser(ALICE, PostgresUsersRepositoryConfiguration.DEFAULT.getPreferredAlgorithm(),
            PostgresUsersRepositoryConfiguration.DEFAULT.getPreferredAlgorithm());
        alice.setPassword("password");

        assertThatThrownBy(() -> postgresUsersDAO.updateUser(alice))
            .isInstanceOf(UsersRepositoryException.class);
        assertThat(postgresUsersDAO.contains(ALICE)).isFalse();
    }

    @Test
    void crossedDelegationsShouldNotDeadlock() {
        addUser(ALICE);
        addUser(BOB);

        // Each transaction holds the lock of the first row it updates while the other one updates its own
        slowDownUpdatesOfUsers();
        try {
            Mono.when(
                    Mono.from(testee().addAuthorizedUser(BOB).forUser(ALICE)).subscribeOn(Schedulers.boundedElastic()),
                    Mono.from(testee().addAuthorizedUser(ALICE).forUser(BOB)).subscribeOn(Schedulers.boundedElastic()))
                .block();
        } finally {
            executeSql("DROP TRIGGER IF EXISTS slow_users_update ON users");
            executeSql("DROP FUNCTION IF EXISTS slow_update()");
        }

        assertThat(Flux.from(testee().authorizedUsers(ALICE)).collectList().block())
            .containsOnly(BOB);
        assertThat(Flux.from(testee().authorizedUsers(BOB)).collectList().block())
            .containsOnly(ALICE);
    }

    @Test
    void clearShouldNotBreakADelegationAddedConcurrently() throws Exception {
        addUser(ALICE);
        addUser(BOB);
        addUser(CEDRIC);
        Mono.from(testee().addAuthorizedUser(ALICE).forUser(BOB)).block();

        // Once BOB's authorized users are read, his transaction waits while CEDRIC is authorized
        executeSql("CREATE OR REPLACE FUNCTION slow_update() RETURNS trigger AS $$ BEGIN PERFORM pg_sleep(1); RETURN NEW; END $$ LANGUAGE plpgsql");
        executeSql("CREATE TRIGGER slow_users_update BEFORE UPDATE ON users FOR EACH ROW WHEN (OLD.username = 'alice') EXECUTE FUNCTION slow_update()");
        try {
            CompletableFuture<Void> removeAll = Mono.from(testee().clear(BOB)).toFuture();
            Thread.sleep(300);
            Mono.from(testee().addAuthorizedUser(CEDRIC).forUser(BOB)).block();
            removeAll.get();
        } finally {
            executeSql("DROP TRIGGER IF EXISTS slow_users_update ON users");
            executeSql("DROP FUNCTION IF EXISTS slow_update()");
        }

        assertThat(Flux.from(testee().authorizedUsers(BOB)).collectList().block())
            .containsOnly(CEDRIC);
        assertThat(Flux.from(testee().delegatedUsers(CEDRIC)).collectList().block())
            .containsOnly(BOB);
        assertThat(Flux.from(testee().delegatedUsers(ALICE)).collectList().block())
            .isEmpty();
    }

    private void slowDownUpdatesOfUsers() {
        executeSql("CREATE OR REPLACE FUNCTION slow_update() RETURNS trigger AS $$ BEGIN PERFORM pg_sleep(0.5); RETURN NEW; END $$ LANGUAGE plpgsql");
        executeSql("CREATE TRIGGER slow_users_update AFTER UPDATE ON users FOR EACH ROW EXECUTE FUNCTION slow_update()");
    }

    private void failUpdatesOfDelegatedUsers() {
        executeSql("CREATE OR REPLACE FUNCTION fail_update() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'injected failure'; END $$ LANGUAGE plpgsql");
        executeSql("CREATE TRIGGER fail_delegated_users_update BEFORE UPDATE OF delegated_users ON users FOR EACH ROW EXECUTE FUNCTION fail_update()");
    }

    private void stopFailingUpdatesOfDelegatedUsers() {
        executeSql("DROP TRIGGER IF EXISTS fail_delegated_users_update ON users");
        executeSql("DROP FUNCTION IF EXISTS fail_update()");
    }

    private void executeSql(String sql) {
        postgresExtension.getDefaultPostgresExecutor()
            .executeVoid(dslContext -> Mono.from(dslContext.query(sql)))
            .block();
    }
}
