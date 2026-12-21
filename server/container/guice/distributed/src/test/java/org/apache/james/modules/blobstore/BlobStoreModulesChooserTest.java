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

import org.apache.james.blob.aes.CryptoConfig;
import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.compaction.ChunkedBlobStoreDAO;
import org.apache.james.blob.compaction.CompactionConfiguration;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.apache.james.blob.zstd.CompressionConfiguration;
import org.junit.jupiter.api.Test;

import com.google.inject.Guice;
import com.google.inject.Key;
import com.google.inject.name.Names;

class BlobStoreModulesChooserTest {
    private final BlobStoreDAO raw = new MemoryBlobStoreDAO();
    private final BlobStoreConfiguration configuration = BlobStoreConfiguration.s3()
        .disableCache()
        .deduplication()
        .noCryptoConfig();

    @Test
    void disablingCompactionShouldKeepS3SlotReadsWithoutRegisteringTasks() {
        assertThat(chunkedDao(configuration))
            .isInstanceOf(ChunkedBlobStoreDAO.class)
            .extracting("underlying")
            .isSameAs(raw);
        assertThat(BlobStoreModulesChooser.chooseCompactionTaskModules(configuration)).isEmpty();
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
