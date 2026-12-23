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

import jakarta.inject.Inject;

import org.apache.james.core.Username;
import org.apache.james.sieverepository.api.exception.QuotaNotFoundException;
import org.apache.james.sieverepository.api.exception.ScriptNotFoundException;
import org.apache.james.sieverepository.api.exception.SieveRepositoryException;
import org.apache.james.user.api.DeleteUserDataTaskStep;
import org.apache.james.util.ReactorUtils;

import com.github.fge.lambdas.Throwing;

import reactor.core.publisher.Mono;

/**
 * Deletes the Sieve scripts, the active script and the Sieve quota of the user, and resets the space used by its scripts.
 *
 * Data already deleted is ignored: this step can be replayed upon failures.
 */
public class SieveUserDeletionTaskStep implements DeleteUserDataTaskStep {
    private static final long NO_SPACE_USED = 0L;

    private final SieveRepository sieveRepository;

    @Inject
    public SieveUserDeletionTaskStep(SieveRepository sieveRepository) {
        this.sieveRepository = sieveRepository;
    }

    @Override
    public StepName name() {
        return new StepName("SieveUserDeletionTaskStep");
    }

    @Override
    public int priority() {
        return 5;
    }

    @Override
    public Mono<Void> deleteUserData(Username username) {
        return Mono.<Void>fromRunnable(Throwing.runnable(() -> {
                deleteScripts(username);
                deleteQuota(username);
            }).sneakyThrow())
            .then(Mono.defer(() -> resetSpaceUsed(username)))
            .subscribeOn(ReactorUtils.BLOCKING_CALL_WRAPPER);
    }

    private void deleteScripts(Username username) throws SieveRepositoryException {
        // The active script can not be deleted
        sieveRepository.setActive(username, SieveRepository.NO_SCRIPT_NAME);
        for (ScriptSummary script : sieveRepository.listScripts(username)) {
            deleteScript(username, script.getName());
        }
    }

    private void deleteScript(Username username, ScriptName scriptName) throws SieveRepositoryException {
        try {
            sieveRepository.deleteScript(username, scriptName);
        } catch (ScriptNotFoundException e) {
            // Concurrently deleted
        }
    }

    private void deleteQuota(Username username) throws SieveRepositoryException {
        try {
            sieveRepository.removeQuota(username);
        } catch (QuotaNotFoundException e) {
            // The user has no specific quota
        }
    }

    private Mono<Void> resetSpaceUsed(Username username) {
        return sieveRepository.resetSpaceUsedReactive(username, NO_SPACE_USED)
            // Some implementations compute the space used from the stored scripts: there is nothing to reset
            .onErrorResume(UnsupportedOperationException.class, e -> Mono.empty());
    }
}
