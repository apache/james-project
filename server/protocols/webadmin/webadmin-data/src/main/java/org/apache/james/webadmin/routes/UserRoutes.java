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

import static org.apache.james.webadmin.Constants.SEPARATOR;
import static spark.Spark.halt;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import jakarta.inject.Inject;

import org.apache.commons.lang3.NotImplementedException;
import org.apache.james.core.Domain;
import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.mailbox.CrossDomainAccess;
import org.apache.james.mailbox.DelegatedSendAs;
import org.apache.james.rrt.api.CanSendFrom;
import org.apache.james.rrt.api.RecipientRewriteTable;
import org.apache.james.rrt.api.RecipientRewriteTableException;
import org.apache.james.user.api.AlreadyExistInUsersRepositoryException;
import org.apache.james.user.api.DelegationStore;
import org.apache.james.user.api.InvalidUsernameException;
import org.apache.james.user.api.UsersRepositoryException;
import org.apache.james.user.api.model.UsernamePredicate;
import org.apache.james.webadmin.Constants;
import org.apache.james.webadmin.Routes;
import org.apache.james.webadmin.UserCondition;
import org.apache.james.webadmin.dto.AddUserRequest;
import org.apache.james.webadmin.dto.AuthorizedUserResponse;
import org.apache.james.webadmin.dto.UserResponse;
import org.apache.james.webadmin.dto.VerifyUserRequest;
import org.apache.james.webadmin.service.UserService;
import org.apache.james.webadmin.utils.ErrorResponder;
import org.apache.james.webadmin.utils.ErrorResponder.ErrorType;
import org.apache.james.webadmin.utils.JsonExtractException;
import org.apache.james.webadmin.utils.JsonExtractor;
import org.apache.james.webadmin.utils.JsonTransformer;
import org.apache.james.webadmin.utils.ParametersExtractor;
import org.apache.james.webadmin.utils.Parsers;
import org.apache.james.webadmin.utils.Responses;
import org.eclipse.jetty.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import spark.HaltException;
import spark.Request;
import spark.Response;
import spark.Service;

public class UserRoutes implements Routes {
    private static final String USER_NAME = ":userName";
    private static final String DELEGATED_USER_NAME = ":delegatedUserName";
    private static final Logger LOGGER = LoggerFactory.getLogger(UserRoutes.class);

    public static final String USERS = "/users";
    private static final String FORCE_PARAM = "force";
    private static final String VERIFY = "verify";
    private static final String AUTHORIZED_USERS = "authorizedUsers";
    private static final String QUERY_PARAM = "query";
    private static final String ANCHOR_PARAM = "anchor";
    private static final String DOMAIN_PARAM = "domain";

    private final UserService userService;
    private final JsonTransformer jsonTransformer;
    private final JsonExtractor<VerifyUserRequest> jsonExtractorVerify;
    private final CanSendFrom canSendFrom;
    private final JsonExtractor<AddUserRequest> jsonExtractor;
    private final DelegationStore delegationStore;
    private final Map<String, UserCondition> userConditionMap;
    // Absent from servers without mailboxes: no delegatee is restricted there
    private final Optional<DelegatedSendAs> delegatedSendAs;

    private Service service;

    public UserRoutes(UserService userService,
                      CanSendFrom canSendFrom,
                      JsonTransformer jsonTransformer,
                      DelegationStore delegationStore,
                      Map<String, UserCondition> userConditionMap) {
        this(userService, canSendFrom, jsonTransformer, delegationStore, userConditionMap, Optional.empty());
    }

    @Inject
    public UserRoutes(UserService userService,
                      CanSendFrom canSendFrom,
                      JsonTransformer jsonTransformer,
                      DelegationStore delegationStore,
                      Map<String, UserCondition> userConditionMap,
                      Optional<DelegatedSendAs> delegatedSendAs) {
        this.delegatedSendAs = delegatedSendAs;
        this.userService = userService;
        this.jsonTransformer = jsonTransformer;
        this.canSendFrom = canSendFrom;
        this.jsonExtractor = new JsonExtractor<>(AddUserRequest.class);
        this.jsonExtractorVerify = new JsonExtractor<>(VerifyUserRequest.class);
        this.delegationStore = delegationStore;
        this.userConditionMap = userConditionMap;
    }

    @Override
    public String getBasePath() {
        return USERS;
    }

    @Override
    public void define(Service service) {
        this.service = service;

        defineGetUsers();

        defineCreateUser();

        defineDeleteUser();

        defineAllowedFromHeaders();

        defineUserExist();

        defineVerifyUsers();

        getDelegatedUsers();

        clearAllDelegatedUsers();

        addDelegatedUser();

        getDelegatedUser();

        removeDelegatedUser();
    }

    public void getDelegatedUsers() {
        service.get(USERS + SEPARATOR + USER_NAME + SEPARATOR + AUTHORIZED_USERS, this::getAuthorizedUsers, jsonTransformer);
    }

    public void clearAllDelegatedUsers() {
        service.delete(USERS + SEPARATOR + USER_NAME + SEPARATOR + AUTHORIZED_USERS, this::clearAllAuthorizedUsers);
    }

    public void addDelegatedUser() {
        service.put(USERS + SEPARATOR + USER_NAME + SEPARATOR + AUTHORIZED_USERS + SEPARATOR + DELEGATED_USER_NAME, this::addAuthorizedUser);
    }

    public void getDelegatedUser() {
        service.get(USERS + SEPARATOR + USER_NAME + SEPARATOR + AUTHORIZED_USERS + SEPARATOR + DELEGATED_USER_NAME, this::getAuthorizedUser, jsonTransformer);
    }

    public void removeDelegatedUser() {
        service.delete(USERS + SEPARATOR + USER_NAME + SEPARATOR + AUTHORIZED_USERS + SEPARATOR + DELEGATED_USER_NAME, this::removeAuthorizedUser);
    }

    public void defineVerifyUsers() {
        service.post(USERS + SEPARATOR + USER_NAME + SEPARATOR + VERIFY, this::verifyUser);
    }

    public void defineDeleteUser() {
        service.delete(USERS + SEPARATOR + USER_NAME, this::removeUser);
    }

    public void defineUserExist() {
        service.head(USERS + SEPARATOR + USER_NAME, this::userExist);
    }

    public void defineCreateUser() {
        service.put(USERS + SEPARATOR + USER_NAME, this::upsertUser);
    }

    public void defineGetUsers() {
        service.get(USERS,
            this::getUsers,
            jsonTransformer);
    }

    public void defineAllowedFromHeaders() {
        service.get(USERS + SEPARATOR + USER_NAME + SEPARATOR + "allowedFromHeaders",
            this::allowedFromHeaders,
            jsonTransformer);
    }

    private List<UserResponse> getUsers(Request request, Response response) {
        Optional<UserCondition> combinedCondition = userConditionMap.entrySet()
            .stream()
            .filter(entry -> request.queryParams().contains(entry.getKey()))
            .map(Map.Entry::getValue)
            .reduce(UserCondition::and);

        Optional<Integer> limit = ParametersExtractor.extractLimit(request).getLimit();
        Optional<UsernamePredicate> prefixPredicate = Optional.ofNullable(request.queryParams(QUERY_PARAM))
            .filter(s -> !s.isEmpty())
            .map(UsernamePredicate::prefix);
        Optional<UsernamePredicate> domainPredicate = Optional.ofNullable(request.queryParams(DOMAIN_PARAM))
            .filter(s -> !s.isEmpty())
            .map(this::parseDomain)
            .map(UsernamePredicate::domain);
        List<UsernamePredicate> predicates = Stream.of(prefixPredicate, domainPredicate)
            .flatMap(Optional::stream)
            .toList();
        Optional<Username> anchor = Optional.ofNullable(request.queryParams(ANCHOR_PARAM))
            .filter(s -> !s.isEmpty())
            .map(Parsers::parseUsername);

        return userService.getUsers(predicates, anchor, limit, combinedCondition);
    }

    private String removeUser(Request request, Response response) {
        Username username = extractUsername(request);
        try {
            userService.removeUser(username);
            return Responses.returnNoContent(response);
        } catch (UsersRepositoryException e) {
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.NO_CONTENT_204)
                .type(ErrorType.INVALID_ARGUMENT)
                .message("The user " + username + " does not exists")
                .cause(e)
                .haltError();
        }
    }

    private String userExist(Request request, Response response) throws UsersRepositoryException {
        Username username = extractUsername(request);
        if (userService.userExists(username)) {
            response.status(HttpStatus.OK_200);
        } else {
            response.status(HttpStatus.NOT_FOUND_404);
        }
        return Constants.EMPTY_BODY;
    }

    private HaltException upsertUser(Request request, Response response) throws Exception {
        Username username = extractUsername(request);
        try {
            boolean isForced = request.queryParams().contains(FORCE_PARAM);
            if (isForced) {
                userService.upsertUser(username, jsonExtractor.parse(request.body()).getPassword());
            } else {
                userService.insertUser(username, jsonExtractor.parse(request.body()).getPassword());
            }
            return halt(HttpStatus.NO_CONTENT_204);
        } catch (JsonExtractException e) {
            throw invalidPasswordPayload();
        } catch (InvalidUsernameException e) {
            LOGGER.info("Invalid username", e);
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.BAD_REQUEST_400)
                .type(ErrorType.INVALID_ARGUMENT)
                .message("Username supplied is invalid")
                .cause(e)
                .haltError();
        } catch (AlreadyExistInUsersRepositoryException e) {
            LOGGER.info(e.getMessage());
            throw ErrorResponder.builder()
                    .statusCode(HttpStatus.CONFLICT_409)
                    .type(ErrorType.WRONG_STATE)
                    .message(e.getMessage())
                    .cause(e)
                    .haltError();
        } catch (UsersRepositoryException e) {
            String errorMessage = String.format("Error while upserting user '%s'", username);
            LOGGER.info(errorMessage, e);
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.INTERNAL_SERVER_ERROR_500)
                .type(ErrorType.SERVER_ERROR)
                .message(errorMessage)
                .cause(e)
                .haltError();
        }
    }

    // Neither logged nor answered with its cause: the Jackson message can quote the password
    private HaltException invalidPasswordPayload() {
        LOGGER.info("Invalid JSON body supplied in a user password request");
        return ErrorResponder.builder()
            .statusCode(HttpStatus.BAD_REQUEST_400)
            .type(ErrorType.INVALID_ARGUMENT)
            .message("JSON payload of the request is not valid")
            .haltError();
    }

    private String verifyUser(Request request, Response response) throws UsersRepositoryException {
        Username username = extractUsername(request);
        try {
            if (userService.verifyUser(username,
                    jsonExtractorVerify.parse(request.body()).getPassword())) {
                response.status(HttpStatus.NO_CONTENT_204);
            } else {
                response.status(HttpStatus.UNAUTHORIZED_401);
            }
            return Constants.EMPTY_BODY;
        } catch (JsonExtractException e) {
            throw invalidPasswordPayload();
        } catch (IllegalArgumentException e) {
            LOGGER.info("Invalid user path", e);
            throw ErrorResponder.builder()
                    .statusCode(HttpStatus.BAD_REQUEST_400)
                    .type(ErrorType.INVALID_ARGUMENT)
                    .message("Invalid user path")
                    .cause(e)
                    .haltError();
        }
    }

    private List<?> getAuthorizedUsers(Request request, Response response) throws UsersRepositoryException {
        try {
            Username baseUser = extractUsername(request);
            boolean withDetails = extractDetails(request);

            if (userService.userExists(baseUser)) {
                if (withDetails) {
                    return Flux.from(delegationStore.authorizedUsers(baseUser))
                        .concatMap(delegatee -> canSendAs(baseUser, delegatee)
                            .map(sendAs -> new AuthorizedUserResponse(delegatee.asString(), sendAs)))
                        .collectList()
                        .block();
                }
                return Flux.from(delegationStore.authorizedUsers(baseUser))
                    .map(Username::asString)
                    .collectList()
                    .block();
            } else {
                throw ErrorResponder.notFound("User '%s' does not exist", baseUser.asString());
            }
        } catch (NotImplementedException e) {
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.METHOD_NOT_ALLOWED_405)
                .type(ErrorType.INVALID_ARGUMENT)
                .message("This version of James does not support delegation.")
                .cause(e)
                .haltError();
        }
    }

    private String clearAllAuthorizedUsers(Request request, Response response) throws UsersRepositoryException {
        try {
            Username baseUser = extractUsername(request);

            if (userService.userExists(baseUser)) {
                // The access goes first, so that a failure never relaxes the restriction of a delegatee keeping it
                List<Username> delegatees = Flux.from(delegationStore.authorizedUsers(baseUser)).collectList().block();
                Mono.from(delegationStore.clear(baseUser)).block();
                Flux.fromIterable(delegatees)
                    .concatMap(delegatee -> liftRestriction(baseUser, delegatee))
                    .then()
                    .block();
                return Constants.EMPTY_BODY;
            } else {
                throw ErrorResponder.notFound("User '%s' does not exist", baseUser.asString());
            }
        } catch (NotImplementedException e) {
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.METHOD_NOT_ALLOWED_405)
                .type(ErrorType.INVALID_ARGUMENT)
                .message("This version of James does not support delegation.")
                .cause(e)
                .haltError();
        }
    }

    private String addAuthorizedUser(Request request, Response response) throws UsersRepositoryException {
        try {
            Username baseUser = extractUsername(request);
            Username delegatedUser = extractDelegatedUsername(request);
            Optional<Boolean> sendAs = extractSendAs(request);

            if (!userService.userExists(baseUser)) {
                throw ErrorResponder.notFound("User '%s' does not exist", baseUser.asString());
            } else {
                if (sendAs.equals(Optional.of(false)) && delegatedSendAs.isEmpty()) {
                    throw ErrorResponder.builder()
                        .statusCode(HttpStatus.BAD_REQUEST_400)
                        .type(ErrorType.INVALID_ARGUMENT)
                        .message("This server cannot restrict a delegated user to sending on behalf of the base user")
                        .haltError();
                }
                boolean isDelegated = isAuthorizedUser(baseUser, delegatedUser);
                // Delegations to a user of another domain predating the cross-domain check can still be updated
                if (!isDelegated && !CrossDomainAccess.isAllowed(baseUser, delegatedUser)) {
                    throw ErrorResponder.builder()
                        .statusCode(HttpStatus.BAD_REQUEST_400)
                        .type(ErrorType.INVALID_ARGUMENT)
                        .message("Cannot delegate '%s' to '%s': cross-domain access is disabled (JVM property %s)",
                            baseUser.asString(), delegatedUser.asString(), CrossDomainAccess.PROPERTY)
                        .haltError();
                }
                // Nothing is written for a user who does not exist
                if (sendAs.equals(Optional.of(false)) && !userService.userExists(delegatedUser)) {
                    throw ErrorResponder.builder()
                        .statusCode(HttpStatus.BAD_REQUEST_400)
                        .type(ErrorType.INVALID_ARGUMENT)
                        .message("User '%s' does not exist", delegatedUser.asString())
                        .haltError();
                }
                // Absent: a new delegatee sends as the base user, an existing one keeps what was set
                Optional<Boolean> wanted = sendAs.or(() -> isDelegated ? Optional.empty() : Optional.of(true));
                // Before the access: a failure never grants more than asked
                wanted.ifPresent(value -> setSendAs(baseUser, delegatedUser, value).block());
                Mono.from(delegationStore
                    .addAuthorizedUser(delegatedUser)
                    .forUser(baseUser))
                    .block();
                return Constants.EMPTY_BODY;
            }
        } catch (NotImplementedException e) {
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.METHOD_NOT_ALLOWED_405)
                .type(ErrorType.INVALID_ARGUMENT)
                .message("This version of James does not support delegation.")
                .cause(e)
                .haltError();
        }
    }

    private String removeAuthorizedUser(Request request, Response response) throws UsersRepositoryException {
        try {
            Username baseUser = extractUsername(request);
            Username delegatedUser = extractDelegatedUsername(request);

            if (!userService.userExists(baseUser)) {
                throw ErrorResponder.notFound("User '%s' does not exist", baseUser.asString());
            } else {
                // The access goes first, so that a failure never relaxes the restriction of a delegatee keeping it
                Mono.from(delegationStore.removeAuthorizedUser(delegatedUser)
                    .forUser(baseUser))
                    .block();
                liftRestriction(baseUser, delegatedUser).block();
                return Constants.EMPTY_BODY;
            }
        } catch (NotImplementedException e) {
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.METHOD_NOT_ALLOWED_405)
                .type(ErrorType.INVALID_ARGUMENT)
                .message("This version of James does not support delegation.")
                .cause(e)
                .haltError();
        }
    }

    private AuthorizedUserResponse getAuthorizedUser(Request request, Response response) throws UsersRepositoryException {
        try {
            Username baseUser = extractUsername(request);
            Username delegatedUser = extractDelegatedUsername(request);

            if (!userService.userExists(baseUser)) {
                throw ErrorResponder.notFound("User '%s' does not exist", baseUser.asString());
            }
            if (!isAuthorizedUser(baseUser, delegatedUser)) {
                throw ErrorResponder.notFound("User '%s' is not a delegated user of '%s'", delegatedUser.asString(), baseUser.asString());
            }
            return new AuthorizedUserResponse(delegatedUser.asString(), canSendAs(baseUser, delegatedUser).block());
        } catch (NotImplementedException e) {
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.METHOD_NOT_ALLOWED_405)
                .type(ErrorType.INVALID_ARGUMENT)
                .message("This version of James does not support delegation.")
                .cause(e)
                .haltError();
        }
    }

    private boolean isAuthorizedUser(Username baseUser, Username delegatedUser) {
        return Boolean.TRUE.equals(Flux.from(delegationStore.authorizedUsers(baseUser))
            .any(delegatedUser::equals)
            .block());
    }

    private Mono<Boolean> canSendAs(Username baseUser, Username delegatedUser) {
        return delegatedSendAs.map(strategy -> Mono.from(strategy.canSendAs(baseUser, delegatedUser)))
            .orElse(Mono.just(true));
    }

    private Mono<Void> setSendAs(Username baseUser, Username delegatedUser, boolean sendAs) {
        return delegatedSendAs.map(strategy -> strategy.setSendAs(baseUser, delegatedUser, sendAs))
            .orElse(Mono.empty());
    }

    // Once the access is removed: a leftover restriction is harmless, as delegating again without sendAs lifts it
    private Mono<Void> liftRestriction(Username baseUser, Username delegatedUser) {
        return setSendAs(baseUser, delegatedUser, true)
            .onErrorResume(e -> {
                LOGGER.warn("Failed to lift the restriction of {} by {}, left stale", delegatedUser.asString(), baseUser.asString(), e);
                return Mono.empty();
            });
    }

    private Optional<Boolean> extractSendAs(Request request) {
        return Optional.ofNullable(request.queryParams("sendAs"))
            .map(value -> parseBoolean("sendAs", value));
    }

    private boolean extractDetails(Request request) {
        return Optional.ofNullable(request.queryParams("details"))
            .map(value -> parseBoolean("details", value))
            .orElse(false);
    }

    private boolean parseBoolean(String parameter, String value) {
        if (value.equalsIgnoreCase("true")) {
            return true;
        }
        if (value.equalsIgnoreCase("false")) {
            return false;
        }
        throw ErrorResponder.builder()
            .statusCode(HttpStatus.BAD_REQUEST_400)
            .type(ErrorType.INVALID_ARGUMENT)
            .message("'%s' must be true or false", parameter)
            .haltError();
    }

    private List<String> allowedFromHeaders(Request request, Response response) {
        Username username = extractUsername(request);

        try {
            if (!userService.userExists(username)) {
                LOGGER.info("Allowed FROM headers requested for an unknown user: '{}", username.asString());
                throw ErrorResponder.builder()
                    .statusCode(HttpStatus.NOT_FOUND_404)
                    .type(ErrorType.INVALID_ARGUMENT)
                    .message(String.format("user '%s' does not exist", username.asString()))
                    .haltError();
            }

            return Flux.from(canSendFrom.allValidFromAddressesForUser(username))
                .map(MailAddress::asString)
                .collect(ImmutableList.toImmutableList())
                .block();
        } catch (RecipientRewriteTable.ErrorMappingException | RecipientRewriteTableException | UsersRepositoryException e) {
            String errorMessage = String.format("Error while listing allowed From headers for user '%s'", username);
            LOGGER.info(errorMessage, e);
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.INTERNAL_SERVER_ERROR_500)
                .type(ErrorType.SERVER_ERROR)
                .message(errorMessage)
                .cause(e)
                .haltError();
        }
    }

    private Domain parseDomain(String domain) {
        try {
            return Domain.of(domain);
        } catch (IllegalArgumentException e) {
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.BAD_REQUEST_400)
                .type(ErrorType.INVALID_ARGUMENT)
                .message("Invalid domain: " + domain)
                .cause(e)
                .haltError();
        }
    }

    private Username extractUsername(Request request) {
        return Parsers.parseUsername(request.params(USER_NAME));
    }

    private Username extractDelegatedUsername(Request request) {
        return Parsers.parseUsername(request.params(DELEGATED_USER_NAME));
    }

}