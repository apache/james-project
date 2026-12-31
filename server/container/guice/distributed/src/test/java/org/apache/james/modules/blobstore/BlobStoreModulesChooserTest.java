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

package org.apache.james.modules.blobstore;

import static org.apache.james.modules.blobstore.BlobCompactionModule.RAW;
import static org.apache.james.modules.blobstore.BlobStoreModulesChooser.CHUNKED;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.apache.james.backends.cassandra.init.configuration.CassandraConfiguration;
import org.apache.james.blob.aes.CryptoConfig;
import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.compaction.BlobReCompactionTask;
import org.apache.james.blob.compaction.ChunkedBlobStoreDAO;
import org.apache.james.blob.compaction.CompactionConfiguration;
import org.apache.james.blob.compaction.CompactionTarget;
import org.apache.james.blob.compaction.InitialBlobCompactionTask;
import org.apache.james.blob.compaction.InitialCompaction;
import org.apache.james.blob.compaction.ReCompaction;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.apache.james.blob.zstd.CompressionConfiguration;
import org.apache.james.json.DTOConverter;
import org.apache.james.lifecycle.api.StartUpCheck;
import org.apache.james.server.task.json.JsonTaskAdditionalInformationSerializer;
import org.apache.james.server.task.json.dto.AdditionalInformationDTO;
import org.apache.james.server.task.json.dto.AdditionalInformationDTOModule;
import org.apache.james.task.TaskExecutionDetails;
import org.apache.james.task.eventsourcing.distributed.RabbitMQWorkQueueConfiguration;
import org.apache.james.task.eventsourcing.distributed.RabbitMQWorkQueueConfiguration$;
import org.apache.james.webadmin.dto.DTOModuleInjections;
import org.junit.jupiter.api.Test;

import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import com.google.inject.name.Names;

class BlobStoreModulesChooserTest {
    private final BlobStoreDAO raw = new MemoryBlobStoreDAO();
    private final BlobStoreConfiguration configuration = BlobStoreConfiguration.s3()
        .disableCache()
        .deduplication()
        .noCryptoConfig();

    @Test
    void disablingCompactionShouldKeepS3SlotReadsAndTaskDetailsWithoutRegisteringTasks() throws Exception {
        assertThat(chunkedDao(configuration))
            .isInstanceOf(ChunkedBlobStoreDAO.class)
            .extracting("underlying")
            .isSameAs(raw);
        assertThat(BlobStoreModulesChooser.chooseCompactionTaskModules(configuration))
            .singleElement()
            .isInstanceOf(BlobCompactionAdditionalInformationModule.class);

        Injector injector = Guice.createInjector(BlobStoreModulesChooser.chooseCompactionTaskModules(configuration));
        TypeLiteral<Set<AdditionalInformationDTOModule<? extends TaskExecutionDetails.AdditionalInformation, ? extends AdditionalInformationDTO>>> dtoModulesType =
            new TypeLiteral<>() { };
        JsonTaskAdditionalInformationSerializer storageSerializer = JsonTaskAdditionalInformationSerializer.of(
            injector.getInstance(Key.get(dtoModulesType)).toArray(AdditionalInformationDTOModule[]::new));
        DTOConverter<TaskExecutionDetails.AdditionalInformation, AdditionalInformationDTO> webAdminConverter =
            new DTOConverter<>(injector.getInstance(Key.get(dtoModulesType, Names.named(DTOModuleInjections.WEBADMIN_DTO))));

        CompactionTarget target = new CompactionTarget(BucketName.DEFAULT, 1, 2);
        Instant timestamp = Instant.parse("2026-01-01T00:00:00Z");
        InitialBlobCompactionTask.Details initial = new InitialBlobCompactionTask.Details(
            target, new InitialCompaction.Result(4, 3, 1, 0), timestamp);
        BlobReCompactionTask.Details reCompaction = new BlobReCompactionTask.Details(
            target, new ReCompaction.Result(2, 1, 3, 1, 0, 0), timestamp);

        assertThat(storageSerializer.deserialize(storageSerializer.serialize(initial))).isEqualTo(initial);
        assertThat(storageSerializer.deserialize(storageSerializer.serialize(reCompaction))).isEqualTo(reCompaction);
        assertThat(webAdminConverter.toDTO(initial)).isNotNull();
        assertThat(webAdminConverter.toDTO(reCompaction)).isNotNull();
    }

    @Test
    void nonS3StorageShouldUseRawDao() {
        assertThat(chunkedDao(BlobStoreConfiguration.builder().cassandra().disableCache().passthrough().noCryptoConfig()))
            .isSameAs(raw);
    }

    @Test
    void enabledCompactionShouldWrapRawDao() {
        assertThat(chunkedDao(configuration.compactionConfig(CompactionConfiguration.DEFAULT)))
            .isInstanceOf(ChunkedBlobStoreDAO.class)
            .extracting("underlying")
            .isSameAs(raw);
    }

    @Test
    void compactionStartUpCheckShouldRejectBlobRecoveryMode() {
        CassandraConfiguration recoveryEnabled = CassandraConfiguration.builder()
            .blobRecoveryMode(CassandraConfiguration.BlobRecoveryMode.ENABLED)
            .build();
        StartUpCheck.CheckResult result = new BlobCompactionRecoveryModeStartUpCheck(Optional.of(recoveryEnabled)).check();

        assertThat(result.isBad()).isTrue();
        assertThat(result.getDescription()).hasValueSatisfying(
            description -> assertThat(description).contains("mailbox.blob.recovery.mode=enabled"));
    }

    @Test
    void compactionStartUpCheckShouldAcceptDefaultRecoveryModeAndNonCassandraDeployments() {
        assertThat(new BlobCompactionRecoveryModeStartUpCheck(Optional.of(CassandraConfiguration.DEFAULT_CONFIGURATION)).check().isGood())
            .isTrue();
        assertThat(new BlobCompactionRecoveryModeStartUpCheck(Optional.empty()).check().isGood())
            .isTrue();
    }

    @Test
    void taskManagerStartUpCheckShouldRejectNonSerializedDistributedWorkQueue() {
        Optional<RabbitMQWorkQueueConfiguration> distributed = Optional.of(RabbitMQWorkQueueConfiguration$.MODULE$.enabled());

        StartUpCheck.CheckResult singleActiveDisabled = new BlobCompactionTaskManagerStartUpCheck(
            distributed, Map.of(BlobCompactionTaskManagerStartUpCheck.SINGLE_ACTIVE_PROPERTY, "false")::get).check();
        assertThat(singleActiveDisabled.isBad()).isTrue();
        assertThat(singleActiveDisabled.getDescription()).hasValueSatisfying(
            description -> assertThat(description).contains(BlobCompactionTaskManagerStartUpCheck.SINGLE_ACTIVE_PROPERTY));

        StartUpCheck.CheckResult qosAboveOne = new BlobCompactionTaskManagerStartUpCheck(
            distributed, Map.of(BlobCompactionTaskManagerStartUpCheck.QOS_PROPERTY, "4")::get).check();
        assertThat(qosAboveOne.isBad()).isTrue();
        assertThat(qosAboveOne.getDescription()).hasValueSatisfying(
            description -> assertThat(description).contains(BlobCompactionTaskManagerStartUpCheck.QOS_PROPERTY));

        StartUpCheck.CheckResult invalidQos = new BlobCompactionTaskManagerStartUpCheck(
            distributed, Map.of(BlobCompactionTaskManagerStartUpCheck.QOS_PROPERTY, "invalid")::get).check();
        assertThat(invalidQos.isBad()).isTrue();

        // Even with task.consumption.enabled=false, declareQueue() still uses singleActive.
        Optional<RabbitMQWorkQueueConfiguration> consumptionDisabled = Optional.of(RabbitMQWorkQueueConfiguration$.MODULE$.disabled());
        StartUpCheck.CheckResult disabledConsumptionSingleActiveOff = new BlobCompactionTaskManagerStartUpCheck(
            consumptionDisabled, Map.of(BlobCompactionTaskManagerStartUpCheck.SINGLE_ACTIVE_PROPERTY, "false")::get).check();
        assertThat(disabledConsumptionSingleActiveOff.isBad()).isTrue();
    }

    @Test
    void taskManagerStartUpCheckShouldAcceptDefaultsAndNonDistributedTaskManagers() {
        Optional<RabbitMQWorkQueueConfiguration> distributed = Optional.of(RabbitMQWorkQueueConfiguration$.MODULE$.enabled());
        Optional<RabbitMQWorkQueueConfiguration> consumptionDisabled = Optional.of(RabbitMQWorkQueueConfiguration$.MODULE$.disabled());

        assertThat(new BlobCompactionTaskManagerStartUpCheck(distributed, Map.<String, String>of()::get).check().isGood())
            .isTrue();
        assertThat(new BlobCompactionTaskManagerStartUpCheck(
            distributed,
            Map.of(
                BlobCompactionTaskManagerStartUpCheck.SINGLE_ACTIVE_PROPERTY, "true",
                BlobCompactionTaskManagerStartUpCheck.QOS_PROPERTY, "1")::get).check().isGood())
            .isTrue();
        assertThat(new BlobCompactionTaskManagerStartUpCheck(
            consumptionDisabled,
            Map.of(BlobCompactionTaskManagerStartUpCheck.QOS_PROPERTY, "4")::get).check().isGood())
            .isTrue();
        assertThat(new BlobCompactionTaskManagerStartUpCheck(
            Optional.empty(),
            Map.of(
                BlobCompactionTaskManagerStartUpCheck.SINGLE_ACTIVE_PROPERTY, "false",
                BlobCompactionTaskManagerStartUpCheck.QOS_PROPERTY, "4")::get).check().isGood())
            .isTrue();
    }

    @Test
    void enabledCompactionShouldRegisterRecoveryModeAndTaskManagerStartUpChecks() {
        BlobStoreConfiguration enabled = configuration.compactionConfig(CompactionConfiguration.DEFAULT);
        Injector injector = Guice.createInjector(BlobStoreModulesChooser.chooseCompactionTaskModules(enabled).stream()
            .filter(module -> !(module instanceof BlobCompactionModule))
            .toList());
        Set<StartUpCheck> checks = injector.getInstance(Key.get(new TypeLiteral<>() { }));

        assertThat(checks)
            .map(Object::getClass)
            .containsExactlyInAnyOrder(
                BlobCompactionRecoveryModeStartUpCheck.class,
                BlobCompactionTaskManagerStartUpCheck.class);
        assertThat(checks).allSatisfy(check -> assertThat(check.check().isGood()).isTrue());

        CassandraConfiguration recoveryEnabled = CassandraConfiguration.builder()
            .blobRecoveryMode(CassandraConfiguration.BlobRecoveryMode.ENABLED)
            .build();
        Injector withRecovery = Guice.createInjector(
            binder -> {
                binder.bind(CassandraConfiguration.class).toInstance(recoveryEnabled);
                binder.bind(RabbitMQWorkQueueConfiguration.class).toInstance(RabbitMQWorkQueueConfiguration$.MODULE$.enabled());
            },
            BlobStoreModulesChooser.chooseCompactionTaskModules(enabled).stream()
                .filter(module -> !(module instanceof BlobCompactionModule))
                .toList().get(1));
        Set<StartUpCheck> recoveryChecks = withRecovery.getInstance(Key.get(new TypeLiteral<>() { }));
        assertThat(recoveryChecks)
            .filteredOn(BlobCompactionRecoveryModeStartUpCheck.class::isInstance)
            .singleElement()
            .satisfies(check -> assertThat(check.check().isBad()).isTrue());
        assertThat(recoveryChecks)
            .filteredOn(BlobCompactionTaskManagerStartUpCheck.class::isInstance)
            .singleElement()
            .satisfies(check -> assertThat(check.check().isGood()).isTrue());
    }

    private BlobStoreDAO chunkedDao(BlobStoreConfiguration config) {
        return Guice.createInjector(binder -> {
            binder.bind(BlobStoreDAO.class).annotatedWith(Names.named(RAW)).toInstance(raw);
            binder.bind(BlobId.Factory.class).toInstance(new PlainBlobId.Factory());
        }, BlobStoreModulesChooser.chooseChunkingModule(config))
            .getInstance(Key.get(BlobStoreDAO.class, Names.named(CHUNKED)));
    }


    @Test
    void provideBlobStoreShouldReturnObjectStoreBlobStoreWhenObjectStoreConfigured() {
        assertThat(BlobStoreModulesChooser.chooseModules(BlobStoreConfiguration.builder()
                    .s3()
                    .disableCache()
                    .deduplication()
                    .noCryptoConfig()))
            .filteredOn(module -> module instanceof BlobStoreModulesChooser.ObjectStorageBlobStoreDAODeclarationModule)
            .hasSize(1);
    }

    @Test
    void provideBlobStoreShouldReturnCassandraBlobStoreWhenCassandraConfigured() {
        assertThat(BlobStoreModulesChooser.chooseModules(BlobStoreConfiguration.builder()
                .cassandra()
                .disableCache()
                .passthrough()
                .noCryptoConfig()))
            .filteredOn(module -> module instanceof BlobStoreModulesChooser.CassandraBlobStoreDAODeclarationModule)
            .hasSize(1);
    }

    @Test
    void provideBlobStoreShouldReturnFileBlobStoreWhenFileConfigured() {
        assertThat(BlobStoreModulesChooser.chooseModules(BlobStoreConfiguration.builder()
                .file()
                .disableCache()
                .passthrough()
                .noCryptoConfig()))
            .filteredOn(module -> module instanceof BlobStoreModulesChooser.FileBlobStoreDAODeclarationModule)
            .hasSize(1);
    }

    @Test
    void provideBlobStoreShouldReturnPostgresBlobStoreWhenPostgresConfigured() {
        assertThat(BlobStoreModulesChooser.chooseModules(BlobStoreConfiguration.builder()
                .postgres()
                .disableCache()
                .passthrough()
                .noCryptoConfig()))
            .filteredOn(module -> module instanceof BlobStoreModulesChooser.PostgresBlobStoreDAODeclarationModule)
            .hasSize(1);
    }

    @Test
    void provideBlobStoreShouldReturnNoEncryptionWhenNoneConfigured() {
        assertThat(BlobStoreModulesChooser.chooseModules(BlobStoreConfiguration.builder()
                    .s3()
                    .disableCache()
                    .deduplication()
                    .noCryptoConfig()))
            .filteredOn(module -> module instanceof BlobStoreModulesChooser.NoEncryptionModule)
            .hasSize(1);
    }

    @Test
    void provideBlobStoreShouldReturnEncryptionWhenConfigured() {
        assertThat(BlobStoreModulesChooser.chooseModules(BlobStoreConfiguration.builder()
                .cassandra()
                .disableCache()
                .passthrough()
                .cryptoConfig(CryptoConfig.builder()
                    .password("myPass".toCharArray())
                    // Hex.encode("salty".getBytes(StandardCharsets.UTF_8))
                    .salt("73616c7479")
                    .build())))
            .filteredOn(module -> module instanceof BlobStoreModulesChooser.EncryptionModule)
            .hasSize(1);
    }

    @Test
    void provideBlobStoreShouldReturnNoCompressionWhenCompressionDisabled() {
        assertThat(BlobStoreModulesChooser.chooseModules(BlobStoreConfiguration.builder()
            .s3()
            .disableCache()
            .deduplication()
            .noCryptoConfig()))
            .filteredOn(module -> module instanceof BlobStoreModulesChooser.NoCompressionModule)
            .hasSize(1);
    }

    @Test
    void provideBlobStoreShouldReturnCompressionWhenConfigured() {
        assertThat(BlobStoreModulesChooser.chooseModules(BlobStoreConfiguration.builder()
            .cassandra()
            .disableCache()
            .passthrough()
            .noCryptoConfig()
            .compressionConfig(CompressionConfiguration.builder()
                .enabled(true)
                .build())))
            .filteredOn(module -> module instanceof BlobStoreModulesChooser.CompressionModule)
            .hasSize(1);
    }
}
