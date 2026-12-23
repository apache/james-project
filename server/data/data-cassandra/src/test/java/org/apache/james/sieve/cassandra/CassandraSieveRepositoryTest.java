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

package org.apache.james.sieve.cassandra;

import static org.apache.james.backends.cassandra.Scenario.Builder.fail;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.james.backends.cassandra.CassandraCluster;
import org.apache.james.backends.cassandra.CassandraClusterExtension;
import org.apache.james.backends.cassandra.components.CassandraDataDefinition;
import org.apache.james.backends.cassandra.components.CassandraMutualizedQuotaDataDefinition;
import org.apache.james.backends.cassandra.components.CassandraQuotaCurrentValueDao;
import org.apache.james.backends.cassandra.components.CassandraQuotaLimitDao;
import org.apache.james.sieverepository.api.ScriptName;
import org.apache.james.sieverepository.api.ScriptSummary;
import org.apache.james.sieverepository.api.SieveRepository;
import org.apache.james.sieverepository.api.SieveUserDeletionTaskStep;
import org.apache.james.sieverepository.api.SieveUsernameChangeTaskStep;
import org.apache.james.sieverepository.lib.SieveRepositoryContract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CassandraSieveRepositoryTest implements SieveRepositoryContract {
    @RegisterExtension
    static CassandraClusterExtension cassandraCluster = new CassandraClusterExtension(CassandraDataDefinition.aggregateModules(
        CassandraSieveRepositoryDataDefinition.MODULE, CassandraMutualizedQuotaDataDefinition.MODULE));

    SieveRepository sieveRepository;
    CassandraSieveQuotaDAO cassandraSieveQuotaDAO;

    @BeforeEach
    void setUp(CassandraCluster cassandra) {
        cassandraSieveQuotaDAO = new CassandraSieveQuotaDAOV2(new CassandraQuotaCurrentValueDao(cassandra.getConf()), new CassandraQuotaLimitDao(cassandra.getConf()));
        sieveRepository = new CassandraSieveRepository(
            new CassandraSieveDAO(cassandra.getConf()),
            cassandraSieveQuotaDAO,
            new CassandraActiveScriptDAO(cassandra.getConf()));
    }

    @Override
    public SieveRepository sieveRepository() {
        return sieveRepository;
    }

    @Test
    void resetSpaceUsedShouldResetSpace() throws Exception {
        sieveRepository.putScript(USERNAME, SCRIPT_NAME, SCRIPT_CONTENT);
        sieveRepository.resetSpaceUsedReactive(USERNAME, 1L).block();

        assertThat(cassandraSieveQuotaDAO.spaceUsedBy(USERNAME).block()).isEqualTo(1L);
    }

    @Test
    void putScriptShouldPropagateStorageFailures(CassandraCluster cassandra) {
        cassandra.getConf().registerScenario(fail()
            .forever()
            .whenQueryStartsWith("INSERT INTO sieve "));

        assertThatThrownBy(() -> sieveRepository.putScript(USERNAME, SCRIPT_NAME, SCRIPT_CONTENT))
            .isInstanceOf(RuntimeException.class);
    }

    @Test
    void usernameChangeShouldMigrateTheActiveScriptWhenListedAsInactive(CassandraCluster cassandra) throws Exception {
        sieveRepository.putScript(USERNAME, SCRIPT_NAME, SCRIPT_CONTENT);
        sieveRepository.setActive(USERNAME, SCRIPT_NAME);
        new CassandraSieveDAO(cassandra.getConf()).updateScriptActivation(USERNAME, SCRIPT_NAME, false).block();

        new SieveUsernameChangeTaskStep(sieveRepository).changeUsername(USERNAME, NEW_USERNAME).block();

        assertThat(sieveRepository.getActive(NEW_USERNAME)).hasContent(SCRIPT_CONTENT.getValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a-stale", "z-stale"})
    void usernameChangeShouldIgnoreOutdatedActiveFlags(String staleName, CassandraCluster cassandra) throws Exception {
        ScriptName staleScript = new ScriptName(staleName);
        sieveRepository.putScript(USERNAME, SCRIPT_NAME, SCRIPT_CONTENT);
        sieveRepository.putScript(USERNAME, staleScript, OTHER_SCRIPT_CONTENT);
        sieveRepository.setActive(USERNAME, SCRIPT_NAME);
        new CassandraSieveDAO(cassandra.getConf()).updateScriptActivation(USERNAME, staleScript, true).block();

        new SieveUsernameChangeTaskStep(sieveRepository).changeUsername(USERNAME, NEW_USERNAME).block();

        assertThat(sieveRepository.getActive(NEW_USERNAME)).hasContent(SCRIPT_CONTENT.getValue());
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
    void userDeletionShouldRemoveTheActiveScriptEntry(CassandraCluster cassandra) throws Exception {
        sieveRepository.putScript(USERNAME, SCRIPT_NAME, SCRIPT_CONTENT);
        sieveRepository.setActive(USERNAME, SCRIPT_NAME);

        new SieveUserDeletionTaskStep(sieveRepository).deleteUserData(USERNAME).block();

        assertThat(new CassandraActiveScriptDAO(cassandra.getConf()).getActiveScriptInfo(USERNAME).blockOptional()).isEmpty();
    }
}
