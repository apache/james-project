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

package org.apache.james.sieve.jpa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.persistence.EntityManager;

import org.apache.james.backends.jpa.JpaTestCluster;
import org.apache.james.sieve.jpa.model.JPASieveQuota;
import org.apache.james.sieve.jpa.model.JPASieveScript;
import org.apache.james.sieverepository.api.ScriptName;
import org.apache.james.sieverepository.api.ScriptSummary;
import org.apache.james.sieverepository.api.SieveRepository;
import org.apache.james.sieverepository.api.SieveUserDeletionTaskStep;
import org.apache.james.sieverepository.api.SieveUsernameChangeTaskStep;
import org.apache.james.sieverepository.api.exception.StorageException;
import org.apache.james.sieverepository.lib.SieveRepositoryContract;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JpaSieveRepositoryTest implements SieveRepositoryContract {

    final JpaTestCluster jpaTestCluster = JpaTestCluster.create(JPASieveScript.class, JPASieveQuota.class);

    SieveRepository sieveRepository;

    @BeforeEach
    void setUp() {
        sieveRepository = new JPASieveRepository(jpaTestCluster.getEntityManagerFactory());
    }

    @AfterEach
    void tearDown() {
        jpaTestCluster.clear("JAMES_SIEVE_SCRIPT", "JAMES_SIEVE_QUOTA");
    }

    @Override
    public SieveRepository sieveRepository() {
        return sieveRepository;
    }

    @Test
    void userDeletionShouldDeleteDuplicatedScripts() throws Exception {
        sieveRepository.putScript(USERNAME, SCRIPT_NAME, SCRIPT_CONTENT);
        EntityManager entityManager = jpaTestCluster.getEntityManagerFactory().createEntityManager();
        entityManager.getTransaction().begin();
        entityManager.persist(JPASieveScript.builder()
            .username(USERNAME.asString())
            .scriptName(SCRIPT_NAME.getValue())
            .scriptContent(OTHER_SCRIPT_CONTENT)
            .build());
        entityManager.getTransaction().commit();
        entityManager.close();

        new SieveUserDeletionTaskStep(sieveRepository).deleteUserData(USERNAME).block();

        assertThat(sieveRepository.listScripts(USERNAME)).isEmpty();
    }

    @Test
    void usernameChangeShouldMigrateScriptsWithAnEmptyName() throws Exception {
        sieveRepository.putScript(USERNAME, SCRIPT_NAME, SCRIPT_CONTENT);
        sieveRepository.setActive(USERNAME, SCRIPT_NAME);
        sieveRepository.renameScript(USERNAME, SCRIPT_NAME, new ScriptName(""));

        new SieveUsernameChangeTaskStep(sieveRepository).changeUsername(USERNAME, NEW_USERNAME).block();

        assertThat(sieveRepository.listScripts(USERNAME)).isEmpty();
        assertThat(sieveRepository.listScripts(NEW_USERNAME))
            .containsExactly(new ScriptSummary(new ScriptName("unnamed"), true, SCRIPT_CONTENT.length()));
    }

    @Test
    void putScriptShouldRejectBlankNames() {
        assertThatThrownBy(() -> sieveRepository.putScript(USERNAME, new ScriptName(" "), SCRIPT_CONTENT))
            .isInstanceOf(StorageException.class);
    }
}
