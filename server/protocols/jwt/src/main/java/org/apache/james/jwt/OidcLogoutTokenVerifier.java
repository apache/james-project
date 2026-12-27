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

package org.apache.james.jwt;

import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.james.oidc.Aud;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.jsonwebtoken.Claims;

/**
 * Validates logout tokens as described in OpenID Connect Back-Channel Logout 1.0, section 2.6: signature against
 * the keys of the provider, issuer, audience, dates, logout event, and absence of nonce.
 */
public class OidcLogoutTokenVerifier {
    private static final Logger LOGGER = LoggerFactory.getLogger(OidcLogoutTokenVerifier.class);

    private static final String LOGOUT_EVENT = "http://schemas.openid.net/event/backchannel-logout";
    private static final Duration CLOCK_SKEW = Duration.ofMinutes(1);
    private static final Duration MAX_AGE = Duration.ofMinutes(10);

    private final PublicKeyProvider publicKeyProvider;
    private final String issuer;
    private final List<Aud> audiences;

    /**
     * @param audiences the token must hold one of them. The audience is not checked when empty.
     */
    public OidcLogoutTokenVerifier(URL jwksUrl, String issuer, List<Aud> audiences) {
        this.publicKeyProvider = JwksPublicKeyProvider.of(jwksUrl);
        this.issuer = issuer;
        this.audiences = audiences;
    }

    /**
     * @return the claims of the token, empty if it is not a valid logout token
     * @throws MissingOrInvalidKeyException if the keys of the provider can not be retrieved
     */
    public Optional<Claims> verify(String logoutToken) throws MissingOrInvalidKeyException {
        return new JwtTokenVerifier(publicKeyProvider)
            .verify(logoutToken)
            .filter(claims -> check(issuer.equals(claims.getIssuer()), "unexpected issuer"))
            .filter(claims -> check(hasExpectedAudience(claims), "unexpected audience"))
            .filter(claims -> check(isRecent(claims.getIssuedAt()), "'iat' is missing or not recent"))
            .filter(claims -> check(hasLogoutEvent(claims), "the logout event is missing"))
            .filter(claims -> check(!claims.containsKey("nonce"), "'nonce' is prohibited"));
    }

    private boolean check(boolean valid, String reason) {
        if (!valid) {
            LOGGER.info("OIDC logout token rejected: {}", reason);
        }
        return valid;
    }

    private boolean hasExpectedAudience(Claims claims) {
        return audiences.isEmpty()
            || (claims.getAudience() != null && audiences.stream().map(Aud::value).anyMatch(claims.getAudience()::contains));
    }

    // 'exp' is validated upon parsing when present, but providers may omit it
    private boolean isRecent(Date issuedAt) {
        Instant now = Instant.now();
        return issuedAt != null
            && !issuedAt.toInstant().isAfter(now.plus(CLOCK_SKEW))
            && !issuedAt.toInstant().isBefore(now.minus(MAX_AGE));
    }

    private boolean hasLogoutEvent(Claims claims) {
        return claims.get("events") instanceof Map<?, ?> events && events.containsKey(LOGOUT_EVENT);
    }
}
