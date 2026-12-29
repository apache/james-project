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

package org.apache.james.crowdsec.client;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeoutException;

import jakarta.inject.Inject;

import org.apache.http.HttpStatus;
import org.apache.http.entity.ContentType;
import org.apache.james.crowdsec.model.CrowdsecDecision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.google.common.collect.ImmutableList;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.timeout.ReadTimeoutException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

public class CrowdsecHttpClient {
    private static final Logger LOGGER = LoggerFactory.getLogger(CrowdsecHttpClient.class);

    private static final String GET_DECISION = "/decisions";

    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final CrowdsecClientConfiguration crowdsecConfiguration;

    @Inject
    public CrowdsecHttpClient(CrowdsecClientConfiguration configuration) {
        this.httpClient = buildReactorNettyHttpClient(configuration);
        this.mapper = new ObjectMapper().registerModule(new Jdk8Module());
        this.crowdsecConfiguration = configuration;
    }

    public Mono<List<CrowdsecDecision>> getCrowdsecDecisions() {
        return getDecisions(GET_DECISION)
            .onErrorResume(CrowdsecHttpClient::isUnavailable, e -> logUnavailable(e)
                .thenReturn(ImmutableList.of()));
    }

    /**
     * @return the decisions applying to this IP, as matched by CrowdSec
     */
    public Mono<List<CrowdsecDecision>> getCrowdsecDecisions(String ip) {
        return getDecisions(GET_DECISION + "?ip=" + URLEncoder.encode(ip, StandardCharsets.UTF_8))
            .onErrorResume(CrowdsecHttpClient::isUnavailable, e -> logUnavailable(e)
                .thenReturn(unavailableDecisions(ip)));
    }

    private static Mono<Void> logUnavailable(Throwable e) {
        return Mono.fromRunnable(() -> LOGGER.warn("CrowdSec did not answer. May need to check that it is running and the CrowdSec configuration.", e));
    }

    // Timeout, connection refused, connection closed before the response... An error returned by CrowdSec is not one of those.
    private static boolean isUnavailable(Throwable e) {
        return e instanceof TimeoutException
            || e instanceof ReadTimeoutException
            || e instanceof IOException;
    }

    private List<CrowdsecDecision> unavailableDecisions(String ip) {
        if (crowdsecConfiguration.isFailClosed()) {
            return ImmutableList.of(CrowdsecDecision.builder()
                .scope("Ip")
                .value(ip)
                .type(CrowdsecDecision.BAN)
                .origin("james-unavailable")
                .build());
        }
        return ImmutableList.of();
    }

    private Mono<List<CrowdsecDecision>> getDecisions(String uri) {
        return httpClient.get()
            .uri(uri)
            .responseSingle((response, body) -> {
                switch (response.status().code()) {
                    case HttpStatus.SC_OK:
                        return body.asString().map(this::parseCrowdsecDecisions);
                    case HttpStatus.SC_FORBIDDEN:
                        return Mono.error(new RuntimeException("Invalid api-key bouncer"));
                    default:
                        return Mono.error(new RuntimeException("Request failed with status code " + response.status().code()));
                }
            })
            .timeout(crowdsecConfiguration.getTimeout());
    }

    private List<CrowdsecDecision> parseCrowdsecDecisions(String json) {
        if (noCrowdsecDecision(json)) {
            return ImmutableList.of();
        } else {
            try {
                return mapper.readValue(json, new TypeReference<>() {});
            } catch (JsonProcessingException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static boolean noCrowdsecDecision(String json) {
        return json.equals("null");
    }

    private HttpClient buildReactorNettyHttpClient(CrowdsecClientConfiguration configuration) {
        return HttpClient.create()
            .disableRetry(true)
            .responseTimeout(configuration.getTimeout())
            .baseUrl(configuration.getUrl().toString())
            .headers(headers -> headers.add("X-Api-Key", configuration.getApiKey()))
            .headers(headers -> headers.add(HttpHeaderNames.ACCEPT, ContentType.APPLICATION_JSON.getMimeType()));
    }
}
