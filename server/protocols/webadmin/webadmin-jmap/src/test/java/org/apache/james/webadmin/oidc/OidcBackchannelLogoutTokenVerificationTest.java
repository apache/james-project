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

package org.apache.james.webadmin.oidc;

import static io.restassured.RestAssured.given;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.apache.james.jmap.oidc.JMAPOidcConfiguration;
import org.apache.james.oidc.Aud;
import org.apache.james.oidc.OidcTokenCache;
import org.apache.james.oidc.Sid;
import org.apache.james.webadmin.WebAdminServer;
import org.apache.james.webadmin.WebAdminUtils;
import org.apache.james.webadmin.utils.JsonTransformer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.sun.net.httpserver.HttpServer;

import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import reactor.core.publisher.Mono;

class OidcBackchannelLogoutTokenVerificationTest {
    private static final String ISSUER = "https://sso.example.com";
    private static final String KID = "key1";
    private static final KeyPair KEY = Jwts.SIG.RS256.keyPair().build();
    private static final KeyPair OTHER_KEY = Jwts.SIG.RS256.keyPair().build();
    private static final Map<String, Object> LOGOUT_EVENT = Map.of("http://schemas.openid.net/event/backchannel-logout", Map.of());

    private HttpServer jwksServer;
    private WebAdminServer webAdminServer;
    private OidcTokenCache oidcTokenCache;

    @BeforeEach
    void setUp() throws Exception {
        jwksServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        jwksServer.createContext("/jwks", exchange -> {
            byte[] body = jwks().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        jwksServer.start();

        oidcTokenCache = mock(OidcTokenCache.class);
        when(oidcTokenCache.invalidate(any())).thenReturn(Mono.empty());
        JMAPOidcConfiguration configuration = JMAPOidcConfiguration.builder()
            .oidcEnabled(false)
            .oidcAudience(Optional.of(List.of(new Aud("other"), new Aud("james"))))
            .oidcJwksUrl(Optional.of(URI.create("http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/jwks").toURL()))
            .oidcIssuer(Optional.of(ISSUER))
            .build();
        webAdminServer = WebAdminUtils.createWebAdminServer(new OidcBackchannelLogoutRoutes(oidcTokenCache, configuration, new JsonTransformer())).start();

        RestAssured.requestSpecification = WebAdminUtils.buildRequestSpecification(webAdminServer)
            .setBasePath(OidcBackchannelLogoutRoutes.BASE_PATH)
            .build();
    }

    @AfterEach
    void tearDown() {
        webAdminServer.destroy();
        jwksServer.stop(0);
    }

    @Test
    void validLogoutTokenShouldInvalidateTheSession() {
        post(sign(logoutToken()), 200);

        verify(oidcTokenCache).invalidate(new Sid("sid1"));
    }

    static Stream<Arguments> invalidLogoutTokens() {
        return Stream.of(
            Arguments.of("unsigned", logoutToken().compact()),
            Arguments.of("symmetric algorithm", logoutToken().header().keyId(KID).and().signWith(Jwts.SIG.HS256.key().build()).compact()),
            Arguments.of("other key", logoutToken().header().keyId(KID).and().signWith(OTHER_KEY.getPrivate()).compact()),
            Arguments.of("wrong issuer", sign(logoutToken().issuer("https://other.example.com"))),
            Arguments.of("wrong audience", sign(logoutToken("unknown"))),
            Arguments.of("no iat", sign(logoutToken().issuedAt(null))),
            Arguments.of("old iat", sign(logoutToken().issuedAt(Date.from(Instant.now().minus(Duration.ofHours(1)))))),
            Arguments.of("future iat", sign(logoutToken().issuedAt(Date.from(Instant.now().plus(Duration.ofHours(1)))))),
            Arguments.of("expired", sign(logoutToken().expiration(Date.from(Instant.now().minus(Duration.ofMinutes(5)))))),
            Arguments.of("no logout event", sign(logoutToken().claim("events", Map.of("other", Map.of())))),
            Arguments.of("nonce", sign(logoutToken().claim("nonce", "abc"))),
            Arguments.of("no sid", sign(logoutToken().claim("sid", null))),
            Arguments.of("not a JWT", "abc"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidLogoutTokens")
    void invalidLogoutTokenShouldBeRejected(String description, String token) {
        post(token, 400);

        verify(oidcTokenCache, never()).invalidate(any());
    }

    @Test
    void shouldReturn503WhenTheKeysAreUnavailable() {
        jwksServer.stop(0);

        post(sign(logoutToken()), 503);

        verify(oidcTokenCache, never()).invalidate(any());
    }

    private void post(String token, int expectedStatus) {
        given()
            .contentType(ContentType.URLENC)
            .formParam("logout_token", token)
        .when()
            .post()
        .then()
            .statusCode(expectedStatus);
    }

    private static JwtBuilder logoutToken() {
        return logoutToken("james");
    }

    private static JwtBuilder logoutToken(String audience) {
        return Jwts.builder()
            .issuer(ISSUER)
            .audience().add(audience).and()
            .issuedAt(new Date())
            .claim("sid", "sid1")
            .claim("events", LOGOUT_EVENT);
    }

    private static String sign(JwtBuilder token) {
        return token.header().keyId(KID).and()
            .signWith(KEY.getPrivate())
            .compact();
    }

    private static String jwks() {
        RSAPublicKey key = (RSAPublicKey) KEY.getPublic();
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return String.format("{\"keys\":[{\"kty\":\"RSA\",\"use\":\"sig\",\"kid\":\"%s\",\"n\":\"%s\",\"e\":\"%s\"}]}",
            KID,
            encoder.encodeToString(key.getModulus().toByteArray()),
            encoder.encodeToString(key.getPublicExponent().toByteArray()));
    }
}
