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

package org.apache.james.sieverepository.api;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import jakarta.inject.Inject;

import org.apache.james.core.Username;
import org.apache.james.core.quota.QuotaSizeLimit;
import org.apache.james.sieverepository.api.exception.QuotaNotFoundException;
import org.apache.james.sieverepository.api.exception.ScriptNotFoundException;
import org.apache.james.sieverepository.api.exception.SieveRepositoryException;
import org.apache.james.sieverepository.api.exception.StorageException;
import org.apache.james.user.api.UsernameChangeTaskStep;
import org.apache.james.util.ReactorUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;

import reactor.core.publisher.Mono;

/**
 * Migrates the Sieve scripts, the active script and the Sieve quota of the old user to the new user.
 *
 * Nothing is removed from the old user before everything had been copied, and copying again a script already copied is a
 * noop: this step can be replayed upon failures.
 *
 * Scripts of the new user are never overwritten: upon name conflicts the script of the old user is copied under another
 * name. The active script and the quota of the old user, if any, take over the ones of the new user.
 */
public class SieveUsernameChangeTaskStep implements UsernameChangeTaskStep {
    private static final Logger LOGGER = LoggerFactory.getLogger(SieveUsernameChangeTaskStep.class);
    private static final ScriptName UNNAMED = new ScriptName("unnamed");

    private final SieveRepository sieveRepository;
    private final SieveUserDeletionTaskStep sieveUserDeletionTaskStep;

    @Inject
    public SieveUsernameChangeTaskStep(SieveRepository sieveRepository) {
        this.sieveRepository = sieveRepository;
        this.sieveUserDeletionTaskStep = new SieveUserDeletionTaskStep(sieveRepository);
    }

    @Override
    public StepName name() {
        return new StepName("SieveUsernameChangeTaskStep");
    }

    @Override
    public int priority() {
        return 5;
    }

    @Override
    public Mono<Void> changeUsername(Username oldUsername, Username newUsername) {
        return Mono.<Void>fromRunnable(Throwing.runnable(() -> {
                Optional<QuotaSizeLimit> initialQuota = findQuota(newUsername);
                try {
                    // Quota first: it applies to the scripts being copied
                    copyQuota(oldUsername, newUsername);
                    copyScripts(oldUsername, newUsername);
                } catch (Exception e) {
                    try {
                        restoreQuota(newUsername, initialQuota);
                    } catch (Exception restoreFailure) {
                        e.addSuppressed(restoreFailure);
                    }
                    throw e;
                }
            }).sneakyThrow())
            .then(Mono.defer(() -> sieveUserDeletionTaskStep.deleteUserData(oldUsername)))
            .subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER);
    }

    private void copyQuota(Username oldUsername, Username newUsername) throws SieveRepositoryException {
        Optional<QuotaSizeLimit> quota = findQuota(oldUsername);
        if (quota.isPresent()) {
            sieveRepository.setQuota(newUsername, quota.get());
        }
    }

    private void restoreQuota(Username username, Optional<QuotaSizeLimit> quota) throws SieveRepositoryException {
        if (quota.isPresent()) {
            sieveRepository.setQuota(username, quota.get());
        } else {
            sieveRepository.removeQuota(username);
        }
    }

    private Optional<QuotaSizeLimit> findQuota(Username username) throws SieveRepositoryException {
        try {
            return Optional.of(sieveRepository.getQuota(username));
        } catch (QuotaNotFoundException e) {
            return Optional.empty();
        }
    }

    private void copyScripts(Username oldUsername, Username newUsername) throws SieveRepositoryException {
        // The active script is the one getActive returns, as it is the one being executed: the active flag of listed scripts
        // can be outdated for Cassandra, and only tells apart scripts with the same content
        Optional<ScriptContent> activeContent = findActiveScript(oldUsername);
        Optional<ScriptName> activeScript = Optional.empty();
        for (ScriptSummary script : sieveRepository.listScripts(oldUsername)) {
            ScriptContent content = readScript(sieveRepository.getScript(oldUsername, script.getName()));
            ScriptName copyName = copyScript(oldUsername, newUsername, script.getName(), content);
            boolean hasActiveContent = activeContent.isPresent() && activeContent.get().equals(content);
            if (hasActiveContent && (script.isActive() || activeScript.isEmpty())) {
                activeScript = Optional.of(copyName);
            }
        }
        if (activeContent.isPresent() && activeScript.isEmpty()) {
            throw new ScriptNotFoundException("Unable to find the active script of " + oldUsername.asString() + " among its scripts: it might have been modified concurrently");
        }
        if (activeScript.isPresent()) {
            sieveRepository.setActive(newUsername, activeScript.get());
        }
    }

    private ScriptName copyScript(Username oldUsername, Username newUsername, ScriptName scriptName, ScriptContent content) throws SieveRepositoryException {
        ScriptName name = nonBlank(scriptName);
        ScriptName copyName = name;
        int suffix = 1;
        while (true) {
            Optional<ScriptContent> existingContent = findScript(newUsername, copyName);
            if (existingContent.isEmpty()) {
                sieveRepository.putScript(newUsername, copyName, content);
                return copyName;
            }
            if (existingContent.get().equals(content)) {
                return copyName;
            }
            copyName = new ScriptName(name.getValue() + "-" + suffix);
            suffix++;
            LOGGER.info("{} already has another Sieve script named {}. Trying to copy the one of {} as {}",
                newUsername.asString(), name.getValue(), oldUsername.asString(), copyName.getValue());
        }
    }

    private Optional<ScriptContent> findScript(Username username, ScriptName name) throws SieveRepositoryException {
        try {
            return Optional.of(readScript(sieveRepository.getScript(username, name)));
        } catch (ScriptNotFoundException e) {
            return Optional.empty();
        }
    }

    private Optional<ScriptContent> findActiveScript(Username username) throws SieveRepositoryException {
        try {
            return Optional.of(readScript(sieveRepository.getActive(username)));
        } catch (ScriptNotFoundException e) {
            return Optional.empty();
        }
    }

    // Scripts can be renamed to an empty name, which neither can be stored nor activated
    private ScriptName nonBlank(ScriptName name) {
        if (name.getValue().isBlank()) {
            return UNNAMED;
        }
        return name;
    }

    private ScriptContent readScript(InputStream inputStream) throws StorageException {
        try (InputStream script = inputStream) {
            // Fails upon malformed content rather than altering it
            return new ScriptContent(StandardCharsets.UTF_8.newDecoder()
                .decode(ByteBuffer.wrap(script.readAllBytes()))
                .toString());
        } catch (IOException e) {
            throw new StorageException(e);
        }
    }
}
