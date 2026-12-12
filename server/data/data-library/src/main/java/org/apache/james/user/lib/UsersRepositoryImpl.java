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

package org.apache.james.user.lib;

import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import jakarta.inject.Inject;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.DefaultUserEntityValidator;
import org.apache.james.UserEntityValidator;
import org.apache.james.core.Domain;
import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.domainlist.api.DomainList;
import org.apache.james.domainlist.api.DomainListException;
import org.apache.james.lifecycle.api.Configurable;
import org.apache.james.user.api.AlreadyExistInUsersRepositoryException;
import org.apache.james.user.api.InvalidUsernameException;
import org.apache.james.user.api.UsersRepository;
import org.apache.james.user.api.UsersRepositoryException;
import org.apache.james.user.api.model.User;
import org.apache.james.user.api.model.UsernamePredicate;
import org.apache.james.user.lib.model.DefaultUser;
import org.apache.james.util.DurationParser;
import org.apache.james.util.lambdas.Throwing;
import org.reactivestreams.Publisher;
import org.slf4j.LoggerFactory;

import com.google.common.base.CharMatcher;
import com.google.common.collect.ImmutableSet;

import reactor.core.publisher.Mono;

public class UsersRepositoryImpl<T extends UsersDAO> implements UsersRepository, Configurable {
    public static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger(UsersRepositoryImpl.class);
    private static String ILLEGAL_USERNAME_CHARACTERS = "\"(),:; <>@[\\]";

    private final DomainList domainList;
    protected final T usersDAO;
    private boolean virtualHosting;
    private Set<Username> administratorIds;
    private long verifyFailureDelay;
    private UserEntityValidator validator;

    @Inject
    public UsersRepositoryImpl(DomainList domainList, T usersDAO) {
        this.domainList = domainList;
        this.usersDAO = usersDAO;
        this.validator = new DefaultUserEntityValidator(this);
    }

    @Inject
    public void setValidator(UserEntityValidator validator) {
        this.validator = validator;
    }

    @Override
    public void configure(HierarchicalConfiguration<ImmutableNode> configuration) throws ConfigurationException {
        virtualHosting = configuration.getBoolean("enableVirtualHosting", usersDAO.getDefaultVirtualHostingValue());

        administratorIds = parseAdministratorId(configuration)
            .orElseGet(() -> parseAdministratorIds(configuration));

        verifyFailureDelay = Optional.ofNullable(configuration.getString("verifyFailureDelay"))
            .map(string -> DurationParser.parse(string, ChronoUnit.SECONDS).toMillis())
            .orElse(0L);
        LOGGER.debug("Init configure users repository with virtualHosting {}, verifyFailureDelay {}",
            virtualHosting, verifyFailureDelay);
    }

    private Optional<Set<Username>> parseAdministratorId(HierarchicalConfiguration<ImmutableNode> configuration) {
        return Optional.ofNullable(configuration.getString("administratorId"))
            .map(id -> ImmutableSet.of(Username.of(id)));
    }

    private Set<Username> parseAdministratorIds(HierarchicalConfiguration<ImmutableNode> configuration) {
        return configuration.configurationsAt("administratorIds")
            .stream()
            .flatMap(e -> Arrays.stream(e.getStringArray("administratorId")))
            .filter(Objects::nonNull)
            .map(Username::of)
            .collect(ImmutableSet.toImmutableSet());
    }

    public void setEnableVirtualHosting(boolean virtualHosting) {
        this.virtualHosting = virtualHosting;
    }

    @Override
    public void assertValid(Username username) throws UsersRepositoryException {
        assertDomainPartValid(username);
        assertLocalPartValid(username);
    }

    @Override
    public Mono<Void> assertValidReactive(Username username) {
        return assertDomainPartValidReactive(username)
            .then(Mono.fromRunnable(Throwing.runnable(() -> assertLocalPartValid(username)).sneakyThrow()));
    }

    protected void assertDomainPartValid(Username username) throws UsersRepositoryException {
        if (supportVirtualHosting()) {
            // need a @ in the username
            if (!username.hasDomainPart()) {
                throw new InvalidUsernameException("Given Username needs to contain a @domainpart");
            } else {
                Domain domain = username.getDomainPart().get();
                try {
                    if (!domainList.containsDomain(domain)) {
                        throw new InvalidUsernameException("Domain does not exist in DomainList");
                    }
                } catch (DomainListException e) {
                    throw new UsersRepositoryException("Unable to query DomainList", e);
                }
            }
        } else {
            // @ only allowed when virtualhosting is supported
            if (username.hasDomainPart()) {
                throw new InvalidUsernameException("Given Username contains a @domainpart but virtualhosting support is disabled");
            }
        }
    }

    protected Mono<Void> assertDomainPartValidReactive(Username username) {
        if (supportVirtualHosting()) {
            // need a @ in the username
            if (!username.hasDomainPart()) {
                return Mono.error(new InvalidUsernameException("Given Username needs to contain a @domainpart"));
            } else {
                Domain domain = username.getDomainPart().get();
                return Mono.from(domainList.containsDomainReactive(domain))
                    .onErrorMap(DomainListException.class, e -> new UsersRepositoryException("Unable to query DomainList", e))
                    .handle((result, sink) -> {
                        if (!result) {
                            sink.error(new InvalidUsernameException("Domain does not exist in DomainList"));
                        } else {
                            sink.complete();
                        }
                    });
            }
        } else {
            // @ only allowed when virtualhosting is supported
            if (username.hasDomainPart()) {
                return Mono.error(new InvalidUsernameException("Given Username contains a @domainpart but virtualhosting support is disabled"));
            } else {
                return Mono.empty();
            }
        }
    }

    protected void assertLocalPartValid(Username username) throws InvalidUsernameException {
        boolean isValid = CharMatcher.anyOf(ILLEGAL_USERNAME_CHARACTERS)
            .matchesNoneOf(username.getLocalPart());
        if (!isValid) {
            throw new InvalidUsernameException(String.format("Given Username '%s' should not contain any of those characters: %s",
                username.asString(), ILLEGAL_USERNAME_CHARACTERS));
        }
    }

    /**
     * Stricter checks only enforced when creating a user, so that already existing users keep working.
     */
    protected void assertLocalPartValidForCreation(Username username) throws InvalidUsernameException {
        String localPart = username.getLocalPart();
        if (localPart.startsWith(".") || localPart.endsWith(".") || localPart.contains("..")) {
            throw new InvalidUsernameException(String.format("Given Username '%s' local part should not start or end with '.' nor contain '..'",
                username.asString()));
        }
        boolean hasInvisibleCharacter = localPart.codePoints()
            .anyMatch(codePoint -> Character.getType(codePoint) == Character.FORMAT
                || Character.getType(codePoint) == Character.CONTROL);
        if (hasInvisibleCharacter) {
            throw new InvalidUsernameException(String.format("Given Username '%s' should not contain invisible (format or control) characters",
                username.asString()));
        }
    }

    @Override
    public void addUser(Username username, String password) throws UsersRepositoryException {
        ensureNoConflict(username);
        assertValid(username);
        assertLocalPartValidForCreation(username);
        usersDAO.addUser(username, password);
    }

    private void ensureNoConflict(Username username) throws UsersRepositoryException {
        try {
            Optional<UserEntityValidator.ValidationFailure> validationFailure = validator.canCreate(username);
            if (validationFailure.isPresent()) {
                throw new AlreadyExistInUsersRepositoryException(validationFailure.get().errorMessage());
            }
        } catch (UsersRepositoryException e) {
            throw e;
        } catch (Exception e) {
            throw new UsersRepositoryException("Unexpected exception", e);
        }
    }

    @Override
    public User getUserByName(Username name) throws UsersRepositoryException {
        return usersDAO.getUserByName(name).orElse(null);
    }

    @Override
    public Optional<Username> test(Username name, String password) throws UsersRepositoryException {
        Optional<? extends User> storedUser = usersDAO.getUserByName(name);
        if (storedUser.isEmpty()) {
            hashForUnknownUser(name, password);
        }
        Optional<? extends User> verifiedUser = storedUser
            .filter(user -> user.verifyPassword(password));
        verifiedUser.ifPresent(user -> rehashIfNeeded(user, password));
        Optional<Username> translatedUsername = verifiedUser.map(User::getUserName);

        if (translatedUsername.isEmpty()) {
            LOGGER.info("Could not retrieve user {}. Password is unverified.", name);
            if (verifyFailureDelay > 0L) {
                try {
                    Thread.sleep(verifyFailureDelay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        return translatedUsername;
    }

    /**
     * Hash the password like for an existing user, so that a failed login takes as long whether the user exists or not.
     */
    private void hashForUnknownUser(Username name, String password) {
        if (password != null) {
            usersDAO.passwordAlgorithm()
                .ifPresent(algorithm -> algorithm.digest(password, name.asString()));
        }
    }

    /**
     * A password stored with another algorithm than the configured one, or with an ISO-8859-1 digest, is hashed again
     * once the user proved to know it.
     */
    private void rehashIfNeeded(User user, String password) {
        if (user instanceof DefaultUser defaultUser && defaultUser.needsRehash(password)) {
            try {
                defaultUser.setPassword(password);
                usersDAO.updateUser(defaultUser);
            } catch (Exception e) {
                LOGGER.warn("Could not hash again the password of {}", user.getUserName().asString(), e);
            }
        }
    }

    @Override
    public void updateUser(User user) throws UsersRepositoryException {
        assertDomainPartValid(user.getUserName());
        usersDAO.updateUser(user);
    }

    @Override
    public void removeUser(Username name) throws UsersRepositoryException {
        assertDomainPartValid(name);
        usersDAO.removeUser(name);
    }

    @Override
    public boolean contains(Username name) throws UsersRepositoryException {
        return usersDAO.contains(name);
    }

    @Override
    public Publisher<Boolean> containsReactive(Username name) {
        return usersDAO.containsReactive(name);
    }

    @Override
    public int countUsers() throws UsersRepositoryException {
        return usersDAO.countUsers();
    }

    @Override
    public Iterator<Username> list() throws UsersRepositoryException {
        return usersDAO.list();
    }

    @Override
    public Publisher<Username> listReactive() {
        return usersDAO.listReactive();
    }

    @Override
    public Publisher<Username> searchPaginated(List<UsernamePredicate> predicates, Optional<Username> anchor, Optional<Integer> limit) {
        return usersDAO.searchPaginated(predicates, anchor, limit);
    }

    @Override
    public Publisher<Username> listUsersOfADomainReactive(Domain domain) {
        return usersDAO.listUsersOfADomainReactive(domain, supportVirtualHosting());
    }

    @Override
    public boolean supportVirtualHosting() {
        return virtualHosting;
    }

    @Override
    public boolean isAdministrator(Username username) throws UsersRepositoryException {
        assertValid(username);

        return administratorIds.contains(username);
    }

    @Override
    public boolean isReadOnly() {
        return false;
    }

    @Override
    public MailAddress getMailAddressFor(Username username) throws UsersRepositoryException {
        try {
            if (supportVirtualHosting()) {
                return new MailAddress(username.asString());
            }
            return MailAddress.of(username.getLocalPart(), domainList.getDefaultDomain());
        } catch (Exception e) {
            throw new UsersRepositoryException("Failed to compute mail address associated with the user", e);
        }
    }
}
