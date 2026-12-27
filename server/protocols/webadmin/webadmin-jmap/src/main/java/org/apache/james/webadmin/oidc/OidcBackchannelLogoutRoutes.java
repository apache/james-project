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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.inject.Inject;

import org.apache.commons.lang3.StringUtils;
import org.apache.james.jmap.oidc.JMAPOidcConfiguration;
import org.apache.james.jwt.MissingOrInvalidKeyException;
import org.apache.james.jwt.OidcLogoutTokenVerifier;
import org.apache.james.oidc.OidcTokenCache;
import org.apache.james.oidc.Sid;
import org.apache.james.webadmin.Constants;
import org.apache.james.webadmin.PublicRoutes;
import org.apache.james.webadmin.utils.ErrorResponder;
import org.apache.james.webadmin.utils.JsonTransformer;
import org.eclipse.jetty.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.base.CharMatcher;
import com.google.common.base.Preconditions;
import com.google.common.base.Splitter;
import com.google.common.io.BaseEncoding;

import spark.Route;
import spark.Service;

public class OidcBackchannelLogoutRoutes implements PublicRoutes {
    public static final String BASE_PATH = "/add-revoked-token";

    private static final Logger LOGGER = LoggerFactory.getLogger(OidcBackchannelLogoutRoutes.class);
    private static final String APPLICATION_FORM_URLENCODED_VALUE = "application/x-www-form-urlencoded";
    private static final String TOKEN_PARAM = "logout_token";
    private static final String SID_PROPERTY = "sid";

    private final OidcTokenCache oidcTokenCache;
    private final Optional<OidcLogoutTokenVerifier> logoutTokenVerifier;
    private final ObjectMapper objectMapper;
    private final JsonTransformer jsonTransformer;

    @Inject
    public OidcBackchannelLogoutRoutes(OidcTokenCache oidcTokenCache, JMAPOidcConfiguration configuration, JsonTransformer jsonTransformer) {
        this.oidcTokenCache = oidcTokenCache;
        this.logoutTokenVerifier = configuration.getJwksUrl()
            .flatMap(jwksUrl -> configuration.getIssuer()
                .map(issuer -> new OidcLogoutTokenVerifier(jwksUrl, issuer, configuration.getAud())));
        if (logoutTokenVerifier.isEmpty()) {
            LOGGER.warn("Logout tokens are not verified: set 'oidc.jwks.url' and 'oidc.issuer' in jmap.properties to enable their verification");
        }
        this.jsonTransformer = jsonTransformer;
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public String getBasePath() {
        return BASE_PATH;
    }

    @Override
    public void define(Service service) {
        service.post(BASE_PATH, addRevokedToken(), jsonTransformer);
    }

    public Route addRevokedToken() {
        return (request, response) -> {
            if (!StringUtils.startsWith(request.contentType(), APPLICATION_FORM_URLENCODED_VALUE)) {
                response.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE_415);
                return "Unsupported Content-Type";
            }

            String token = request.queryParams(TOKEN_PARAM);
            Preconditions.checkArgument(StringUtils.isNotEmpty(token), "Missing logout token");

            Sid sid = extractSidFromLogoutToken(token);
            LOGGER.debug("Add new revoked token has sid: {}", sid);
            oidcTokenCache.invalidate(sid).block();
            return Constants.EMPTY_BODY;
        };
    }

    private Sid extractSidFromLogoutToken(String token) {
        try {
            return Optional.ofNullable(extractClaims(token).get(SID_PROPERTY))
                .map(s -> (String) s)
                .filter(sid -> !sid.isEmpty())
                // The sid ends up in the logs: only printable ASCII
                .filter(sid -> CharMatcher.inRange('!', '~').matchesAllOf(sid))
                .map(Sid::new)
                .orElseThrow(() -> new IllegalArgumentException("Unable to extract Sid from logout token"));
        } catch (MissingOrInvalidKeyException e) {
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.SERVICE_UNAVAILABLE_503)
                .type(ErrorResponder.ErrorType.SERVER_ERROR)
                .message("The keys of the OIDC provider are unavailable")
                .haltError();
        } catch (Exception exception) {
            // The cause is not chained: its message can quote the decoded payload
            throw new IllegalArgumentException("Unable to extract Sid from logout token");
        }
    }

    private Map<String, Object> extractClaims(String token) throws JsonProcessingException {
        if (logoutTokenVerifier.isPresent()) {
            return logoutTokenVerifier.get().verify(token)
                .orElseThrow(() -> new IllegalArgumentException("Invalid logout token"));
        }
        return decodePayload(token);
    }

    private Map<String, Object> decodePayload(String token) throws JsonProcessingException {
        List<String> parts = Splitter.on('.')
            .trimResults()
            .omitEmptyStrings()
            .splitToList(token);
        if (parts.size() < 2) {
            throw new IllegalArgumentException("JWT does not contain the mandatory 2 parts");
        }

        String payloadJson = new String(BaseEncoding.base64Url().decode(parts.get(1)), StandardCharsets.UTF_8);
        return objectMapper.readValue(payloadJson, new TypeReference<>() {
        });
    }
}
