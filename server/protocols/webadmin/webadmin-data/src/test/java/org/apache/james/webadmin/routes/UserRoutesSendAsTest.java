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

package org.apache.james.webadmin.routes;

import static io.restassured.RestAssured.given;
import static io.restassured.RestAssured.when;
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static net.javacrumbs.jsonunit.core.Option.IGNORING_ARRAY_ORDER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import org.apache.james.core.Domain;
import org.apache.james.core.Username;
import org.apache.james.domainlist.api.mock.SimpleDomainList;
import org.apache.james.mailbox.DelegatedSendAs;
import org.apache.james.rrt.lib.AliasReverseResolverImpl;
import org.apache.james.rrt.lib.CanSendFromImpl;
import org.apache.james.rrt.memory.MemoryRecipientRewriteTable;
import org.apache.james.user.memory.MemoryDelegationStore;
import org.apache.james.user.memory.MemoryUsersRepository;
import org.apache.james.webadmin.WebAdminServer;
import org.apache.james.webadmin.WebAdminUtils;
import org.apache.james.webadmin.service.UserService;
import org.apache.james.webadmin.utils.JsonTransformer;
import org.eclipse.jetty.http.HttpStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableMap;

import io.restassured.RestAssured;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class UserRoutesSendAsTest {
    private static final Domain DOMAIN = Domain.of("domain.tld");
    private static final Username ALICE = Username.of("alice@domain.tld");
    private static final Username BOB = Username.of("bob@domain.tld");
    private static final Username CEDRIC = Username.of("cedric@domain.tld");
    private static final Domain OTHER_DOMAIN = Domain.of("other.tld");
    private static final Username DAVID = Username.of("david@other.tld");

    // The delegator / delegatee pairs restricted to sending on behalf
    static class MemoryDelegatedSendAs implements DelegatedSendAs {
        private final Set<String> restrictions = new HashSet<>();

        @Override
        public Mono<Boolean> canSendAs(Username delegator, Username delegatee) {
            return Mono.fromCallable(() -> !restrictions.contains(key(delegator, delegatee)));
        }

        @Override
        public Mono<Void> setSendAs(Username delegator, Username delegatee, boolean sendAs) {
            return Mono.fromRunnable(() -> {
                if (sendAs) {
                    restrictions.remove(key(delegator, delegatee));
                } else {
                    restrictions.add(key(delegator, delegatee));
                }
            });
        }

        boolean isRestricted(Username delegator, Username delegatee) {
            return restrictions.contains(key(delegator, delegatee));
        }

        private String key(Username delegator, Username delegatee) {
            return delegator.asString() + "/" + delegatee.asString();
        }
    }

    private MemoryDelegationStore delegationStore;
    private WebAdminServer webAdminServer;

    WebAdminServer start(Optional<DelegatedSendAs> delegatedSendAs) throws Exception {
        SimpleDomainList domainList = new SimpleDomainList();
        domainList.addDomain(DOMAIN);
        domainList.addDomain(OTHER_DOMAIN);
        MemoryUsersRepository usersRepository = MemoryUsersRepository.withVirtualHosting(domainList);
        usersRepository.addUser(ALICE, "secret");
        usersRepository.addUser(BOB, "secret");
        usersRepository.addUser(CEDRIC, "secret");
        usersRepository.addUser(DAVID, "secret");
        MemoryRecipientRewriteTable recipientRewriteTable = new MemoryRecipientRewriteTable();
        recipientRewriteTable.setDomainList(domainList);
        delegationStore = new MemoryDelegationStore();
        webAdminServer = WebAdminUtils.createWebAdminServer(new UserRoutes(new UserService(usersRepository),
                new CanSendFromImpl(new AliasReverseResolverImpl(recipientRewriteTable)), new JsonTransformer(),
                delegationStore, ImmutableMap.of(), delegatedSendAs))
            .start();
        RestAssured.requestSpecification = WebAdminUtils.buildRequestSpecification(webAdminServer)
            .setBasePath(UserRoutes.USERS)
            .build();
        return webAdminServer;
    }

    @AfterEach
    void tearDown() {
        webAdminServer.destroy();
    }

    @Nested
    class WithMailboxes {
        private MemoryDelegatedSendAs delegatedSendAs;

        @BeforeEach
        void setUp() throws Exception {
            delegatedSendAs = new MemoryDelegatedSendAs();
            start(Optional.of(delegatedSendAs));
        }

        @Test
        void putWithoutSendAsShouldLetTheDelegateeSendAs() {
            delegatedSendAs.setSendAs(ALICE, BOB, false).block();

            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld")
                .then().statusCode(HttpStatus.OK_200);

            // A leftover restriction is reset
            assertThat(delegatedSendAs.isRestricted(ALICE, BOB)).isFalse();
        }

        @Test
        void putShouldRejectAUserOfAnotherDomain() {
            when().put("/alice@domain.tld/authorizedUsers/david@other.tld")
                .then()
                .statusCode(HttpStatus.BAD_REQUEST_400)
                .body("message", is("Cannot delegate 'alice@domain.tld' to 'david@other.tld': cross-domain access is disabled (JVM property james.rights.crossdomain.allow)"));

            assertThat(Flux.from(delegationStore.authorizedUsers(ALICE)).collectList().block()).isEmpty();
        }

        @Test
        void putShouldSucceedForAnExistingDelegationToAnotherDomain() {
            // Created before cross-domain checks
            Mono.from(delegationStore.addAuthorizedUser(ALICE, DAVID)).block();

            when().put("/alice@domain.tld/authorizedUsers/david@other.tld?sendAs=false")
                .then()
                .statusCode(HttpStatus.OK_200);

            assertThat(delegatedSendAs.isRestricted(ALICE, DAVID)).isTrue();
        }

        @Test
        void putWithSendAsFalseShouldRejectAnUnknownDelegatee() {
            when().put("/alice@domain.tld/authorizedUsers/ghost@domain.tld?sendAs=false")
                .then()
                .statusCode(HttpStatus.BAD_REQUEST_400)
                .body("message", is("User 'ghost@domain.tld' does not exist"));

            assertThat(delegatedSendAs.isRestricted(ALICE, Username.of("ghost@domain.tld"))).isFalse();
            assertThat(Flux.from(delegationStore.authorizedUsers(ALICE)).collectList().block()).isEmpty();
        }

        @Test
        void putWithSendAsFalseShouldRestrictTheDelegatee() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=false")
                .then().statusCode(HttpStatus.OK_200);

            assertThat(delegatedSendAs.isRestricted(ALICE, BOB)).isTrue();
            assertThat(Flux.from(delegationStore.authorizedUsers(ALICE)).collectList().block()).containsOnly(BOB);
        }

        @Test
        void putWithoutSendAsShouldKeepTheRestrictionOfAnExistingDelegatee() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=false");

            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld")
                .then().statusCode(HttpStatus.OK_200);

            assertThat(delegatedSendAs.isRestricted(ALICE, BOB)).isTrue();
        }

        @Test
        void putWithSendAsTrueShouldLiftTheRestriction() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=false");

            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=true")
                .then().statusCode(HttpStatus.OK_200);

            assertThat(delegatedSendAs.isRestricted(ALICE, BOB)).isFalse();
        }

        @Test
        void putShouldRejectAnInvalidSendAs() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=maybe")
                .then().statusCode(HttpStatus.BAD_REQUEST_400);

            assertThat(Flux.from(delegationStore.authorizedUsers(ALICE)).collectList().block()).isEmpty();
        }

        @Test
        void getShouldExposeSendAs() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=false");

            String body = when().get("/alice@domain.tld/authorizedUsers/bob@domain.tld")
                .then().statusCode(HttpStatus.OK_200)
                .extract().body().asString();

            assertThatJson(body).isEqualTo("{\"username\":\"bob@domain.tld\",\"sendAs\":false}");
        }

        @Test
        void getShouldReturnNotFoundWhenNotADelegatee() {
            when().get("/alice@domain.tld/authorizedUsers/bob@domain.tld")
                .then().statusCode(HttpStatus.NOT_FOUND_404);
        }

        @Test
        void listShouldBeUnchangedByDefault() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=false");

            String body = when().get("/alice@domain.tld/authorizedUsers")
                .then().statusCode(HttpStatus.OK_200)
                .extract().body().asString();

            assertThatJson(body).isEqualTo("[\"bob@domain.tld\"]");
        }

        @Test
        void listWithDetailsShouldExposeSendAs() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=false");
            when().put("/alice@domain.tld/authorizedUsers/cedric@domain.tld");

            String body = given().queryParam("details", "true")
                .get("/alice@domain.tld/authorizedUsers")
                .then().statusCode(HttpStatus.OK_200)
                .extract().body().asString();

            assertThatJson(body).when(IGNORING_ARRAY_ORDER).isEqualTo("[" +
                "{\"username\":\"bob@domain.tld\",\"sendAs\":false}," +
                "{\"username\":\"cedric@domain.tld\",\"sendAs\":true}]");
        }

        @Test
        void deleteShouldLiftTheRestriction() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=false");

            when().delete("/alice@domain.tld/authorizedUsers/bob@domain.tld")
                .then().statusCode(HttpStatus.OK_200);

            assertThat(delegatedSendAs.isRestricted(ALICE, BOB)).isFalse();
        }

        @Test
        void clearShouldLiftTheRestrictions() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=false");
            when().put("/alice@domain.tld/authorizedUsers/cedric@domain.tld?sendAs=false");

            when().delete("/alice@domain.tld/authorizedUsers")
                .then().statusCode(HttpStatus.OK_200);

            assertThat(delegatedSendAs.isRestricted(ALICE, BOB)).isFalse();
            assertThat(delegatedSendAs.isRestricted(ALICE, CEDRIC)).isFalse();
        }
    }

    @Nested
    class WithoutMailboxes {
        @BeforeEach
        void setUp() throws Exception {
            start(Optional.empty());
        }

        @Test
        void putWithSendAsFalseShouldBeRejected() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld?sendAs=false")
                .then().statusCode(HttpStatus.BAD_REQUEST_400);

            assertThat(Flux.from(delegationStore.authorizedUsers(ALICE)).collectList().block()).isEmpty();
        }

        @Test
        void getShouldSayTheDelegateeSendsAs() {
            when().put("/alice@domain.tld/authorizedUsers/bob@domain.tld");

            String body = when().get("/alice@domain.tld/authorizedUsers/bob@domain.tld")
                .then().statusCode(HttpStatus.OK_200)
                .extract().body().asString();

            assertThatJson(body).isEqualTo("{\"username\":\"bob@domain.tld\",\"sendAs\":true}");
        }
    }
}
