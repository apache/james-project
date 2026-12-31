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

import java.security.NoSuchAlgorithmException;
import java.security.spec.InvalidKeySpecException;
import java.util.List;
import java.util.Optional;

import org.apache.james.backends.cassandra.init.configuration.CassandraConfiguration;
import org.apache.james.blob.aes.AESBlobStoreDAO;
import org.apache.james.blob.aes.CryptoConfig;
import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.ObjectStorageHealthCheck;
import org.apache.james.blob.cassandra.CassandraBlobStoreDAO;
import org.apache.james.blob.cassandra.cache.CachedBlobStore;
import org.apache.james.blob.compaction.ChunkedBlobStoreDAO;
import org.apache.james.blob.file.FileBlobStoreDAO;
import org.apache.james.blob.objectstorage.aws.S3BlobStoreConfiguration;
import org.apache.james.blob.objectstorage.aws.S3BlobStoreDAO;
import org.apache.james.blob.objectstorage.aws.S3RequestOption;
import org.apache.james.blob.objectstorage.aws.sse.S3SSECConfiguration;
import org.apache.james.blob.objectstorage.aws.sse.S3SSECustomerKeyFactory;
import org.apache.james.blob.objectstorage.aws.sse.S3SSECustomerKeyFactory.SingleCustomerKeyFactory;
import org.apache.james.blob.postgres.PostgresBlobStoreDAO;
import org.apache.james.blob.zstd.CompressionConfiguration;
import org.apache.james.blob.zstd.ZstdBlobStoreDAO;
import org.apache.james.core.healthcheck.HealthCheck;
import org.apache.james.lifecycle.api.StartUpCheck;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.modules.blobstore.validation.BlobStoreConfigurationValidationStartUpCheck.StorageStrategySupplier;
import org.apache.james.modules.blobstore.validation.StoragePolicyConfigurationSanityEnforcementModule;
import org.apache.james.modules.mailbox.BlobStoreAPIModule;
import org.apache.james.modules.mailbox.CassandraBlobStoreDependenciesModule;
import org.apache.james.modules.mailbox.DefaultBucketModule;
import org.apache.james.modules.objectstorage.S3BlobStoreModule;
import org.apache.james.modules.objectstorage.S3BucketModule;
import org.apache.james.server.blob.deduplication.DeDuplicationBlobStore;
import org.apache.james.server.blob.deduplication.PassThroughBlobStore;
import org.apache.james.server.blob.deduplication.StorageStrategy;
import org.apache.james.server.core.MissingArgumentException;
import org.apache.james.task.eventsourcing.distributed.RabbitMQWorkQueueConfiguration;

import com.google.common.collect.ImmutableList;
import com.google.inject.AbstractModule;
import com.google.inject.Key;
import com.google.inject.Module;
import com.google.inject.Provides;
import com.google.inject.Scopes;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.multibindings.OptionalBinder;
import com.google.inject.name.Named;
import com.google.inject.name.Names;

import modules.BlobPostgresModule;

public class BlobStoreModulesChooser {
    static final String CHUNKED = "chunked";
    private static final String ENCRYPTION = "encryption";

    static class CassandraBlobStoreDAODeclarationModule extends AbstractModule {
        @Override
        protected void configure() {
            install(new CassandraBlobStoreDependenciesModule());
            install(new DefaultBucketModule());

            bind(BlobStoreDAO.class).annotatedWith(Names.named(RAW)).to(CassandraBlobStoreDAO.class);
        }
    }

    static class ObjectStorageBlobStoreDAODeclarationModule extends AbstractModule {
        @Override
        protected void configure() {
            install(new S3BlobStoreModule());
            install(new S3BucketModule());

            bind(BlobStoreDAO.class).annotatedWith(Names.named(RAW)).to(S3BlobStoreDAO.class)
                .in(Scopes.SINGLETON);
            Multibinder.newSetBinder(binder(), HealthCheck.class).addBinding().to(ObjectStorageHealthCheck.class);
        }

        @Provides
        @Singleton
        S3RequestOption provideS3RequestOption(S3BlobStoreConfiguration configuration) throws InvalidKeySpecException, NoSuchAlgorithmException {
            return new S3RequestOption(ssecOption(configuration), configuration.ifNoneMatchEnabled());
        }

        private S3RequestOption.SSEC ssecOption(S3BlobStoreConfiguration configuration) throws InvalidKeySpecException, NoSuchAlgorithmException {
            if (!configuration.ssecEnabled()) {
                return S3RequestOption.DEFAULT.ssec();
            }
            S3SSECConfiguration ssecConfiguration = configuration.getSSECConfiguration()
                .orElseThrow(() -> new MissingArgumentException("SSEC is enabled but no configuration is provided"));

            S3SSECustomerKeyFactory sseCustomerKeyFactory = new SingleCustomerKeyFactory((S3SSECConfiguration.Basic) ssecConfiguration);
            return new S3RequestOption.SSEC(true, Optional.of(sseCustomerKeyFactory));
        }
    }

    static class FileBlobStoreDAODeclarationModule extends AbstractModule {
        @Override
        protected void configure() {
            install(new DefaultBucketModule());

            bind(BlobStoreDAO.class).annotatedWith(Names.named(RAW)).to(FileBlobStoreDAO.class);
        }
    }

    static class PostgresBlobStoreDAODeclarationModule extends AbstractModule {
        @Override
        protected void configure() {
            install(new BlobPostgresModule());

            install(new DefaultBucketModule());

            bind(BlobStoreDAO.class).annotatedWith(Names.named(RAW)).to(PostgresBlobStoreDAO.class);
        }
    }

    static class NoCompressionModule extends AbstractModule {
        @Provides
        @Singleton
        BlobStoreDAO blobStoreDAO(@Named(ENCRYPTION) BlobStoreDAO encryption) {
            return encryption;
        }
    }

    static class CompressionModule extends AbstractModule {
        private final CompressionConfiguration compressionConfiguration;

        CompressionModule(CompressionConfiguration compressionConfiguration) {
            this.compressionConfiguration = compressionConfiguration;
        }

        @Provides
        @Singleton
        BlobStoreDAO blobStoreDAO(@Named(ENCRYPTION) BlobStoreDAO encryption, MetricFactory metricFactory) {
            return new ZstdBlobStoreDAO(encryption, compressionConfiguration, metricFactory);
        }

        @Provides
        CompressionConfiguration compressionConfiguration() {
            return compressionConfiguration;
        }
    }

    static class ChunkingModule extends AbstractModule {
        @Provides
        @Singleton
        @Named(CHUNKED)
        BlobStoreDAO chunked(@Named(RAW) BlobStoreDAO raw, BlobId.Factory blobIdFactory) {
            return new ChunkedBlobStoreDAO(raw, blobIdFactory);
        }
    }

    static class NoChunkingModule extends AbstractModule {
        @Override
        protected void configure() {
            bind(BlobStoreDAO.class).annotatedWith(Names.named(CHUNKED)).to(Key.get(BlobStoreDAO.class, Names.named(RAW)));
        }
    }

    static class NoEncryptionModule extends AbstractModule {
        @Provides
        @Singleton
        @Named(ENCRYPTION)
        BlobStoreDAO blobStoreDAO(@Named(CHUNKED) BlobStoreDAO chunked) {
            return chunked;
        }
    }

    static class EncryptionModule extends AbstractModule {
        private final CryptoConfig cryptoConfig;

        EncryptionModule(CryptoConfig cryptoConfig) {
            this.cryptoConfig = cryptoConfig;
        }

        @Provides
        @Singleton
        @Named(ENCRYPTION)
        BlobStoreDAO blobStoreDAO(@Named(CHUNKED) BlobStoreDAO chunked) {
            return new AESBlobStoreDAO(chunked, cryptoConfig);
        }

        @Provides
        CryptoConfig cryptoConfig() {
            return cryptoConfig;
        }
    }

    public static List<Module> chooseModules(BlobStoreConfiguration choosingConfiguration) {
        return ImmutableList.<Module>builder()
            .add(chooseBlobStoreDAOModule(choosingConfiguration.getImplementation()))
            .add(chooseChunkingModule(choosingConfiguration))
            .add(chooseEncryptionModule(choosingConfiguration.getCryptoConfig()))
            .add(chooseCompressionModule(choosingConfiguration.getCompressionConfiguration()))
            .addAll(chooseStoragePolicyModule(choosingConfiguration.storageStrategy()))
            .add(new StoragePolicyConfigurationSanityEnforcementModule())
            .add(binder -> binder.bind(BlobStoreConfiguration.class).toInstance(choosingConfiguration))
            .add(binder -> binder.bind(StorageStrategySupplier.class).toInstance(choosingConfiguration::storageStrategy))
            .build();
    }

    public static List<Module> chooseCompactionTaskModules(BlobStoreConfiguration configuration) {
        ImmutableList.Builder<Module> modules = ImmutableList.<Module>builder()
            // Stored compaction task details must remain readable by GET /tasks when compaction is disabled.
            .add(new BlobCompactionAdditionalInformationModule());
        configuration.getCompactionConfiguration().ifPresent(compactionConfiguration -> {
            modules.add(new BlobCompactionModule(compactionConfiguration));
            modules.add(binder -> {
                OptionalBinder.newOptionalBinder(binder, CassandraConfiguration.class);
                OptionalBinder.newOptionalBinder(binder, RabbitMQWorkQueueConfiguration.class);
                Multibinder<StartUpCheck> startUpChecks = Multibinder.newSetBinder(binder, StartUpCheck.class);
                startUpChecks.addBinding().to(BlobCompactionRecoveryModeStartUpCheck.class);
                startUpChecks.addBinding().to(BlobCompactionTaskManagerStartUpCheck.class);
            });
        });
        return modules.build();
    }

    public static Module chooseChunkingModule(BlobStoreConfiguration configuration) {
        // Previously compacted messages still reference slots when compaction tasks are disabled.
        if (configuration.getImplementation() == BlobStoreConfiguration.BlobStoreImplName.S3) {
            return new ChunkingModule();
        }
        return new NoChunkingModule();
    }

    public static Module chooseBlobStoreDAOModule(BlobStoreConfiguration.BlobStoreImplName implementation) {
        switch (implementation) {
            case CASSANDRA:
                return new CassandraBlobStoreDAODeclarationModule();
            case S3:
                return new ObjectStorageBlobStoreDAODeclarationModule();
            case FILE:
                return new FileBlobStoreDAODeclarationModule();
            case POSTGRES:
                return new PostgresBlobStoreDAODeclarationModule();
            default:
                throw new RuntimeException("Unsupported blobStore implementation " + implementation);
        }
    }

    public static Module chooseEncryptionModule(Optional<CryptoConfig> cryptoConfig) {
        Optional<Module> encryptionModule = cryptoConfig.map(EncryptionModule::new);
        return encryptionModule.orElse(new NoEncryptionModule());
    }

    public static Module chooseCompressionModule(CompressionConfiguration compressionConfiguration) {
        if (compressionConfiguration.enabled()) {
            return new CompressionModule(compressionConfiguration);
        }
        return new NoCompressionModule();
    }

    public static List<Module> chooseStoragePolicyModule(StorageStrategy storageStrategy) {
        switch (storageStrategy) {
            case DEDUPLICATION:
                Module deduplicationBlobModule = binder -> binder.bind(BlobStore.class)
                    .annotatedWith(Names.named(CachedBlobStore.BACKEND))
                    .to(DeDuplicationBlobStore.class);
                return ImmutableList.of(new BlobDeduplicationGCModule(), deduplicationBlobModule);
            case PASSTHROUGH:
                Module passThroughBlobModule = binder -> binder.bind(BlobStore.class)
                    .annotatedWith(Names.named(CachedBlobStore.BACKEND))
                    .to(PassThroughBlobStore.class);
                return ImmutableList.of(new BlobStoreAPIModule(), passThroughBlobModule);
            default:
                throw new RuntimeException("Unknown storage strategy " + storageStrategy.name());
        }
    }
}
