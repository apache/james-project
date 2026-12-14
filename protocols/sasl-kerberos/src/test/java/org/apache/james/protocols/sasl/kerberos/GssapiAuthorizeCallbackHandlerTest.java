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

package org.apache.james.protocols.sasl.kerberos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import javax.security.auth.callback.NameCallback;
import javax.security.auth.callback.UnsupportedCallbackException;
import javax.security.sasl.AuthorizeCallback;

import org.apache.james.core.Domain;
import org.apache.james.core.Username;
import org.apache.james.protocols.api.sasl.SaslAuthenticationResult;
import org.apache.james.protocols.api.sasl.SaslAuthenticator;
import org.apache.james.protocols.api.sasl.SaslFailure;
import org.apache.james.protocols.api.sasl.SaslIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class GssapiAuthorizeCallbackHandlerTest {
    private static Stream<Arguments> normalizationCollisions() {
        return Stream.of(
            Arguments.of("alice@[EXAMPLE.COM]", "alice@EXAMPLE.COM"),
            Arguments.of("alice@EXAMPLE.K", "alice@EXAMPLE.K"));
    }

    @Test
    void shouldAuthorizeCanonicalSelfIdentity() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity), RealmMapping.REALM_AS_DOMAIN);
        AuthorizeCallback callback = new AuthorizeCallback("alice@EXAMPLE.COM", "alice@EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        SaslIdentity expectedIdentity = new SaslIdentity(Username.of("alice@example.com"), Username.of("alice@example.com"));
        assertThat(identity.get()).isEqualTo(expectedIdentity);
        assertThat(callback.isAuthorized()).isTrue();
        assertThat(callback.getAuthorizedID()).isEqualTo("alice@example.com");
    }

    @Test
    void shouldRejectNonCanonicalPrincipalComponentCase() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity), RealmMapping.REALM_AS_DOMAIN);
        AuthorizeCallback callback = new AuthorizeCallback("Alice@EXAMPLE.COM", "Alice@EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class,
                actual -> assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.MALFORMED)));
    }

    @Test
    void shouldRejectNonCanonicalRealmCase() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity), RealmMapping.REALM_AS_DOMAIN);
        AuthorizeCallback callback = new AuthorizeCallback("alice@example.com", "alice@example.com");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class,
                actual -> assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.MALFORMED)));
    }

    @ParameterizedTest
    @MethodSource("normalizationCollisions")
    void shouldRejectAuthenticationIdentityNormalizationCollisions(String authenticationId, String collidingCanonicalIdentity) throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity), RealmMapping.REALM_AS_DOMAIN);
        AuthorizeCallback callback = new AuthorizeCallback(authenticationId, authenticationId);

        assertThat(Username.of(authenticationId)).isEqualTo(Username.of(collidingCanonicalIdentity));

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class,
                actual -> assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.MALFORMED)));
    }

    @Test
    void shouldAuthorizeThroughTheConfiguredRealmMapping() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            new RealmMapping(Map.of("CORP.EXAMPLE.COM", Domain.of("example.com"))));
        AuthorizeCallback callback = new AuthorizeCallback("alice@CORP.EXAMPLE.COM", "alice@CORP.EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isEqualTo(new SaslIdentity(Username.of("alice@example.com"), Username.of("alice@example.com")));
        assertThat(callback.isAuthorized()).isTrue();
        assertThat(callback.getAuthorizedID()).isEqualTo("alice@example.com");
    }

    @Test
    void shouldRejectPrincipalOfAnUnmappedRealm() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            new RealmMapping(Map.of("CORP.EXAMPLE.COM", Domain.of("example.com"))));
        AuthorizeCallback callback = new AuthorizeCallback("alice@EXAMPLE.COM", "alice@EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class,
                actual -> assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.AUTHENTICATION_FAILED)));
    }

    @Test
    void shouldAuthorizeTheUserTheDirectoryHoldsThePrincipalFor() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        List<String> lookups = new ArrayList<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            PrincipalResolver.directory("krbPrincipalName", (attribute, principal) -> {
                lookups.add(attribute + "=" + principal);
                return Optional.of(Username.of("martin.dupont@anfsi.example.com"));
            }));
        AuthorizeCallback callback = new AuthorizeCallback("martin.dupont@KRB.EXAMPLE.COM", "martin.dupont@KRB.EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        Username expected = Username.of("martin.dupont@anfsi.example.com");
        assertThat(identity.get()).isEqualTo(new SaslIdentity(expected, expected));
        assertThat(callback.isAuthorized()).isTrue();
        assertThat(callback.getAuthorizedID()).isEqualTo("martin.dupont@anfsi.example.com");
        // the echoed authorization identity is the same principal: looked up once
        assertThat(lookups).containsExactly("krbPrincipalName=martin.dupont@KRB.EXAMPLE.COM");
    }

    @Test
    void shouldRejectAPrincipalTheDirectoryDoesNotHold() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            PrincipalResolver.directory("krbPrincipalName", (attribute, principal) -> Optional.empty()));
        AuthorizeCallback callback = new AuthorizeCallback("alice@EXAMPLE.COM", "alice@EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class,
                actual -> assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.AUTHENTICATION_FAILED)));
    }

    @Test
    void shouldReportADirectoryFailureAsAServerError() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        RuntimeException outage = new RuntimeException("LDAP down");
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            PrincipalResolver.directory("krbPrincipalName", (attribute, principal) -> {
                throw outage;
            }));
        AuthorizeCallback callback = new AuthorizeCallback("alice@EXAMPLE.COM", "alice@EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class, actual -> {
                assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.SERVER_ERROR);
                assertThat(actual.failure().cause()).contains(outage);
            }));
    }

    @Test
    void shouldResolveARequestedPrincipalAuthorizationIdentityThroughTheDirectory() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            PrincipalResolver.directory("krbPrincipalName", (attribute, principal) -> Optional.of(Username.of(
                principal.substring(0, principal.indexOf('@')) + "@mail.example.com"))));
        AuthorizeCallback callback = new AuthorizeCallback("alice@EXAMPLE.COM", "bob@EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isEqualTo(new SaslIdentity(Username.of("alice@mail.example.com"), Username.of("bob@mail.example.com")));
    }

    @Test
    void shouldAuthorizeTheUserTheDirectoryHoldsThePrincipalNameFor() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        List<String> lookups = new ArrayList<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            PrincipalResolver.normalizedDirectory("uid", "KRB.EXAMPLE.COM", (attribute, name) -> {
                lookups.add(attribute + "=" + name);
                return Optional.of(Username.of("martin.dupont@anfsi.example.com"));
            }));
        AuthorizeCallback callback = new AuthorizeCallback("martin.dupont@KRB.EXAMPLE.COM", "martin.dupont@KRB.EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        Username expected = Username.of("martin.dupont@anfsi.example.com");
        assertThat(identity.get()).isEqualTo(new SaslIdentity(expected, expected));
        assertThat(callback.isAuthorized()).isTrue();
        // the realm is dropped: only the name is looked up
        assertThat(lookups).containsExactly("uid=martin.dupont");
    }

    @Test
    void shouldRejectAPrincipalOfAnotherRealmThanTheServiceOne() throws Exception {
        // With a cross-realm trust, alice@OTHER.REALM authenticates as well: she must not log in as the alice of
        // EXAMPLE.COM, the realm of the service
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        List<String> lookups = new ArrayList<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            PrincipalResolver.normalizedDirectory("uid", "EXAMPLE.COM", (attribute, name) -> {
                lookups.add(attribute + "=" + name);
                return Optional.of(Username.of("alice@example.com"));
            }));
        AuthorizeCallback callback = new AuthorizeCallback("alice@OTHER.REALM", "alice@OTHER.REALM");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
        assertThat(lookups).isEmpty();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class,
                actual -> assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.AUTHENTICATION_FAILED)));
    }

    @Test
    void shouldRejectAPrincipalOfSeveralComponents() throws Exception {
        // alice/admin is another principal than alice: it must not log in as the user named alice
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        List<String> lookups = new ArrayList<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            PrincipalResolver.normalizedDirectory("uid", "EXAMPLE.COM", (attribute, name) -> {
                lookups.add(attribute + "=" + name);
                return Optional.of(Username.of("alice@example.com"));
            }));
        AuthorizeCallback callback = new AuthorizeCallback("alice/admin@EXAMPLE.COM", "alice/admin@EXAMPLE.COM");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
        assertThat(lookups).isEmpty();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class,
                actual -> assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.AUTHENTICATION_FAILED)));
    }

    @Test
    void shouldRejectARequestedPrincipalAuthorizationIdentityOfAnotherRealmThanTheServiceOne() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity),
            PrincipalResolver.normalizedDirectory("uid", "EXAMPLE.COM", (attribute, name) -> Optional.of(Username.of(name + "@example.com"))));
        AuthorizeCallback callback = new AuthorizeCallback("alice@EXAMPLE.COM", "bob@OTHER.REALM");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
    }

    @Test
    void shouldRejectMalformedAuthorizationIdentity() throws Exception {
        AtomicReference<SaslIdentity> identity = new AtomicReference<>();
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(authorizing(identity), RealmMapping.REALM_AS_DOMAIN);
        AuthorizeCallback callback = new AuthorizeCallback("alice@EXAMPLE.COM", "bob@exa mple.com");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(identity.get()).isNull();
        assertThat(callback.isAuthorized()).isFalse();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class,
                actual -> assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.MALFORMED)));
    }

    @Test
    void shouldPreserveTypedAuthorizationFailure() throws Exception {
        SaslFailure failure = SaslFailure.delegationForbidden(
            Username.of("alice@example.com"), Username.of("bob@example.com"), "Delegation is forbidden.");
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(failing(failure), RealmMapping.REALM_AS_DOMAIN);
        AuthorizeCallback callback = new AuthorizeCallback("alice@EXAMPLE.COM", "bob@example.com");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(callback.isAuthorized()).isFalse();
        assertThat(testee.result()).contains(new SaslAuthenticationResult.Failure(failure));
    }

    @Test
    void shouldRejectMalformedIdentity() throws Exception {
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(failing(
            SaslFailure.authenticationFailed(Optional.empty(), Optional.empty(), "unused")), RealmMapping.REALM_AS_DOMAIN);
        AuthorizeCallback callback = new AuthorizeCallback("", "");

        testee.handle(new AuthorizeCallback[] {callback});

        assertThat(callback.isAuthorized()).isFalse();
        assertThat(testee.result()).hasValueSatisfying(result -> assertThat(result)
            .isInstanceOfSatisfying(SaslAuthenticationResult.Failure.class,
                actual -> assertThat(actual.failure().type()).isEqualTo(SaslFailure.Type.MALFORMED)));
    }

    @Test
    void shouldRejectUnexpectedCallback() {
        GssapiAuthorizeCallbackHandler testee = new GssapiAuthorizeCallbackHandler(failing(
            SaslFailure.authenticationFailed(Optional.empty(), Optional.empty(), "unused")), RealmMapping.REALM_AS_DOMAIN);

        assertThatThrownBy(() -> testee.handle(new NameCallback[] {new NameCallback("name")}))
            .isInstanceOf(UnsupportedCallbackException.class);
    }

    private SaslAuthenticator authorizing(AtomicReference<SaslIdentity> identity) {
        return new SaslAuthenticator() {
            @Override
            public SaslAuthenticationResult authenticatePassword(Username authenticationId, Optional<Username> authorizationId, String password) {
                throw new UnsupportedOperationException();
            }

            @Override
            public SaslAuthenticationResult authorize(SaslIdentity value) {
                identity.set(value);
                return new SaslAuthenticationResult.Success(value);
            }
        };
    }

    private SaslAuthenticator failing(SaslFailure failure) {
        return new SaslAuthenticator() {
            @Override
            public SaslAuthenticationResult authenticatePassword(Username authenticationId, Optional<Username> authorizationId, String password) {
                throw new UnsupportedOperationException();
            }

            @Override
            public SaslAuthenticationResult authorize(SaslIdentity identity) {
                return new SaslAuthenticationResult.Failure(failure);
            }
        };
    }
}
