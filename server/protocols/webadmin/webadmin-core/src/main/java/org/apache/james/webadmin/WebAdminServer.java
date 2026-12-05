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

package org.apache.james.webadmin;

import static org.apache.james.webadmin.utils.ErrorResponder.ErrorType.INVALID_ARGUMENT;
import static org.apache.james.webadmin.utils.ErrorResponder.ErrorType.NOT_FOUND;
import static org.apache.james.webadmin.utils.ErrorResponder.ErrorType.SERVER_ERROR;
import static org.eclipse.jetty.http.HttpStatus.BAD_REQUEST_400;
import static org.eclipse.jetty.http.HttpStatus.INTERNAL_SERVER_ERROR_500;
import static org.eclipse.jetty.http.HttpStatus.NOT_FOUND_404;
import static spark.Spark.halt;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.apache.james.lifecycle.api.Startable;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.util.Port;
import org.apache.james.webadmin.authentication.AuthenticationFilter;
import org.apache.james.webadmin.jettyserver.EmbeddedJettyFactory;
import org.apache.james.webadmin.mdc.LoggingRequestFilter;
import org.apache.james.webadmin.mdc.LoggingResponseFilter;
import org.apache.james.webadmin.mdc.MDCCleanupFilter;
import org.apache.james.webadmin.mdc.MDCFilter;
import org.apache.james.webadmin.metric.MetricPostFilter;
import org.apache.james.webadmin.metric.MetricPreFilter;
import org.apache.james.webadmin.routes.CORSRoute;
import org.apache.james.webadmin.utils.ErrorResponder;
import org.apache.james.webadmin.utils.JsonExtractException;
import org.eclipse.jetty.io.EofException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import spark.Filter;
import spark.Service;
import spark.embeddedserver.EmbeddedServers;
import spark.routematch.RouteMatch;
import spark.utils.SparkUtils;

public class WebAdminServer implements Startable {
    private static final Logger LOGGER = LoggerFactory.getLogger(WebAdminServer.class);

    public static final int DEFAULT_PORT = 8080;
    private static final int DEFAULTS = -1;
    private static final String AUTHENTICATION_DONE = "webadmin-authentication-done";
    private static final String ALL_ACCEPT_TYPES = "*/*";
    private static final Splitter PATH_SPLITTER = Splitter.on('/').omitEmptyStrings();

    private final WebAdminConfiguration configuration;
    private final List<Routes> privateRoutes;
    private final List<PublicRoutes> publicRoutes;
    private final Service service;
    private final AuthenticationFilter authenticationFilter;
    private final MetricFactory metricFactory;
    private final LoggingRequestFilter loggingRequestFilter;

    public enum Identifiers {
        JAMES_JETTY
    }

    @Inject
    protected WebAdminServer(WebAdminConfiguration configuration,
                             @Named("webAdminRoutes") List<Routes> routesList,
                             AuthenticationFilter authenticationFilter,
                             MetricFactory metricFactory,
                             LoggingRequestFilter loggingRequestFilter) {
        this.configuration = configuration;
        this.privateRoutes = privateRoutes(routesList);
        this.publicRoutes = publicRoutes(routesList);
        this.authenticationFilter = authenticationFilter;
        this.metricFactory = metricFactory;
        this.loggingRequestFilter = loggingRequestFilter;

        EmbeddedServers.add(
            Identifiers.JAMES_JETTY,
            new EmbeddedJettyFactory().withTrustedProxies(configuration.getTrustedProxies()));
        this.service = Service.ignite();
    }

    private static List<Routes> privateRoutes(List<Routes> routes) {
        return routes.stream()
            .filter(route -> !(route instanceof PublicRoutes))
            .collect(ImmutableList.toImmutableList());
    }

    private static List<PublicRoutes> publicRoutes(List<Routes> routes) {
        return routes.stream()
            .filter(PublicRoutes.class::isInstance)
            .map(PublicRoutes.class::cast)
            .collect(ImmutableList.toImmutableList());
    }

    public WebAdminServer start() {
        service.embeddedServerIdentifier(Identifiers.JAMES_JETTY);
        service.initExceptionHandler(e -> {
            throw new RuntimeException(e);
        });
        if (configuration.isEnabled()) {
            service.threadPool(configuration.getMaxThreadCount().orElse(DEFAULTS), configuration.getMinThreadCount().orElse(DEFAULT_PORT), DEFAULTS);
            service.ipAddress(listeningIP());
            service.port(configuration.getPort().get().getValue());
            // Forwarded headers are only applied to the requests of the configured trusted proxies
            service.untrustForwardHeaders();
            configureExceptionHanding();
            configureHTTPS();
            configureCORS();
            configureMetrics();
            service.before((request, response) -> response.type(Constants.JSON_CONTENT_TYPE));
            configureMDC();
            privateRoutes.forEach(routes -> routes.define(service));
            publicRoutes.forEach(routes -> routes.define(service));
            configureAuthentication();

            Mono.fromRunnable(service::awaitInitialization)
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(Duration.ofSeconds(10))
                .doOnSuccess(started -> LOGGER.info("Web admin server started on port {}", service.port()))
                .doOnError(TimeoutException.class, e -> LOGGER.error("Web admin server did not started in time, likely there was a port conflict. Please check webadmin port setting."))
                .block();
        }
        return this;
    }

    /**
     * A single filter, on all paths, decides from the path itself whether the request needs authentication.
     *
     * Spark only runs a filter whose accept type matches the Accept header of the request: the filter is thus
     * registered for each accept type of the routes, so that no route can be reached without it.
     */
    private void configureAuthentication() {
        List<List<String>> privatePaths = pathSegments(privateRoutes);
        List<List<String>> publicPaths = pathSegments(publicRoutes);
        Filter filter = (request, response) -> {
            if (request.headers(AuthenticationFilter.METHOD_OVERRIDE_HEADER) != null) {
                halt(BAD_REQUEST_400, AuthenticationFilter.METHOD_OVERRIDE_HEADER + " is not supported");
            }
            if (request.attribute(AUTHENTICATION_DONE) != null) {
                return;
            }
            List<String> segments = segments(request.uri());
            boolean isPublic = publicPaths.stream().anyMatch(path -> startsWith(segments, path))
                && privatePaths.stream().noneMatch(path -> startsWith(segments, path));
            if (!isPublic) {
                authenticationFilter.handle(request, response);
            }
            request.attribute(AUTHENTICATION_DONE, true);
        };

        Stream.concat(Stream.of(ALL_ACCEPT_TYPES), service.routes().stream().map(RouteMatch::getAcceptType))
            .filter(Objects::nonNull)
            .distinct()
            .forEach(acceptType -> service.before(SparkUtils.ALL_PATHS, acceptType, filter));
    }

    private static List<List<String>> pathSegments(List<? extends Routes> routes) {
        return routes.stream()
            .map(Routes::getBasePath)
            .filter(Objects::nonNull)
            .map(WebAdminServer::segments)
            .collect(ImmutableList.toImmutableList());
    }

    // Like Spark route matching, empty path segments are ignored
    private static List<String> segments(String path) {
        return PATH_SPLITTER.splitToList(path);
    }

    private static boolean startsWith(List<String> segments, List<String> prefix) {
        return segments.size() >= prefix.size() && segments.subList(0, prefix.size()).equals(prefix);
    }

    private String listeningIP() {
        try {
            if (configuration.getHost().equals("0.0.0.0")) {
                return configuration.getHost();
            }
            return InetAddress.getByName(configuration.getHost()).getHostAddress();
        } catch (UnknownHostException e) {
            throw new RuntimeException(e);
        }
    }

    private void configureMDC() {
        service.before(new MDCFilter());
        service.before(loggingRequestFilter);
        service.after(new LoggingResponseFilter());
        service.after(new MDCCleanupFilter());
    }

    private void configureMetrics() {
        service.before(new MetricPreFilter(metricFactory));
        service.after(new MetricPostFilter());
    }

    private void configureHTTPS() {
        if (configuration.isTlsEnabled()) {
            TlsConfiguration tlsConfiguration = configuration.getTlsConfiguration();
            service.secure(tlsConfiguration.getKeystoreFilePath(),
                tlsConfiguration.getKeystorePassword(),
                tlsConfiguration.getTruststoreFilePath(),
                tlsConfiguration.getTruststorePassword());
            LOGGER.info("Web admin set up to use HTTPS");
        }
    }

    private void configureCORS() {
        if (configuration.isEnableCORS()) {
            service.before(new CORSFilter(configuration.getUrlCORSOrigin()));
            new CORSRoute().define(service);
            LOGGER.info("Web admin set up to enable CORS from {}", configuration.getUrlCORSOrigin());
        }
    }

    private void configureExceptionHanding() {
        service.notFound((req, res) -> ErrorResponder.builder()
            .statusCode(NOT_FOUND_404)
            .type(NOT_FOUND)
            .message("%s %s can not be found", req.requestMethod(), req.uri())
            .asString());

        service.internalServerError((req, res) -> ErrorResponder.builder()
            .statusCode(INTERNAL_SERVER_ERROR_500)
            .type(SERVER_ERROR)
            .message("WebAdmin encountered an unexpected internal error")
            .asString());

        service.exception(JsonExtractException.class, (ex, req, res) -> {
            LOGGER.info("Invalid JSON body supplied in the user request", ex);
            res.status(BAD_REQUEST_400);
            res.body(ErrorResponder.builder()
                .statusCode(BAD_REQUEST_400)
                .type(INVALID_ARGUMENT)
                .message("JSON payload of the request is not valid")
                .cause(ex)
                .asString());
        });

        service.exception(EofException.class, (ex, req, res) -> LOGGER.info("Transfer aborted by the client"));

        service.exception(IllegalArgumentException.class, (ex, req, res) -> {
            LOGGER.info("Invalid arguments supplied in the user request", ex);
            res.status(BAD_REQUEST_400);
            res.body(ErrorResponder.builder()
                .statusCode(BAD_REQUEST_400)
                .type(INVALID_ARGUMENT)
                .message("Invalid arguments supplied in the user request")
                .cause(ex)
                .asString());
        });

        service.exception(Exception.class, (ex, req, res) -> {
            LOGGER.error("Unexpected error calling {} {}", req.requestMethod(), req.uri(), ex);
            res.status(INTERNAL_SERVER_ERROR_500);
            res.body(ErrorResponder.builder()
                .statusCode(INTERNAL_SERVER_ERROR_500)
                .type(SERVER_ERROR)
                .message("WebAdmin encountered an unexpected internal error")
                .cause(ex)
                .asString());
        });
    }

    @PreDestroy
    public void destroy() {
        if (configuration.isEnabled()) {
            service.stop();
            service.awaitStop();
            LOGGER.info("Web admin server stopped");
        }
    }

    public Port getPort() {
        return new Port(service.port());
    }
}
