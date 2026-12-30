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

package org.apache.james.blob.postgres;

import static org.apache.james.blob.api.BlobStoreDAOFixture.TEST_BLOB_ID;
import static org.apache.james.blob.api.BlobStoreDAOFixture.TEST_BUCKET_NAME;
import static org.apache.james.blob.postgres.PostgresBlobStoreDAO.CHUNK_SIZE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.james.backends.postgres.PostgresExtension;
import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BlobStoreDAOContract;
import org.apache.james.blob.api.MetadataAwareBlobStoreDAOContract;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.util.concurrency.ConcurrentTestRunner;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class PostgresBlobStoreDAOTest implements BlobStoreDAOContract, MetadataAwareBlobStoreDAOContract {
    static Duration CONCURRENT_TEST_DURATION = Duration.ofMinutes(5);

    @RegisterExtension
    static PostgresExtension postgresExtension = PostgresExtension.withoutRowLevelSecurity(PostgresBlobStorageDataDefinition.MODULE, PostgresExtension.PoolSize.LARGE);

    private PostgresBlobStoreDAO blobStore;

    @BeforeEach
    void setUp() {
        blobStore = new PostgresBlobStoreDAO(postgresExtension.getDefaultPostgresExecutor(), new PlainBlobId.Factory());
    }

    @Override
    public BlobStoreDAO testee() {
        return blobStore;
    }

    @Override
    @Disabled("Not supported")
    public void listBucketsShouldReturnBucketsWithNoBlob() {
    }

    @Override
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("blobs")
    public void concurrentSaveByteSourceShouldReturnConsistentValues(String description, BlobStoreDAO.BytesBlob bytes) throws ExecutionException, InterruptedException {
        Mono.from(testee().save(TEST_BUCKET_NAME, TEST_BLOB_ID, bytes)).block();
        ConcurrentTestRunner.builder()
            .randomlyDistributedReactorOperations(
                (threadNumber, step) -> testee().save(TEST_BUCKET_NAME, TEST_BLOB_ID, bytes.asByteSource()),
                (threadNumber, step) -> checkConcurrentSaveOperation(bytes.payload())
            )
            .threadCount(5)
            .operationCount(10)
            .runSuccessfullyWithin(CONCURRENT_TEST_DURATION);
    }

    @Override
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("blobs")
    public void concurrentSaveInputStreamShouldReturnConsistentValues(String description, BlobStoreDAO.BytesBlob bytes) throws ExecutionException, InterruptedException {
        Mono.from(testee().save(TEST_BUCKET_NAME, TEST_BLOB_ID, bytes)).block();
        ConcurrentTestRunner.builder()
            .randomlyDistributedReactorOperations(
                (threadNumber, step) -> testee().save(TEST_BUCKET_NAME, TEST_BLOB_ID, bytes.asInputStream()),
                (threadNumber, step) -> checkConcurrentSaveOperation(bytes.payload())
            )
            .threadCount(5)
            .operationCount(10)
            .runSuccessfullyWithin(CONCURRENT_TEST_DURATION);
    }

    @Override
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource(value = "blobs")
    public void concurrentSaveBytesShouldReturnConsistentValues(String description, BlobStoreDAO.BytesBlob bytes) throws ExecutionException, InterruptedException {
        Mono.from(testee().save(TEST_BUCKET_NAME, TEST_BLOB_ID, bytes)).block();
        ConcurrentTestRunner.builder()
            .randomlyDistributedReactorOperations(
                (threadNumber, step) -> testee().save(TEST_BUCKET_NAME, TEST_BLOB_ID, bytes),
                (threadNumber, step) -> checkConcurrentSaveOperation(bytes.payload())
            )
            .threadCount(5)
            .operationCount(10)
            .runSuccessfullyWithin(Duration.ofMinutes(10));
    }

    @ParameterizedTest
    @ValueSource(ints = {CHUNK_SIZE - 1, CHUNK_SIZE, CHUNK_SIZE + 1, 2 * CHUNK_SIZE, 5 * CHUNK_SIZE + 3})
    void readShouldReturnSavedBlobAroundChunkSize(int size) {
        byte[] data = randomBytes(size);
        BlobStoreDAO.BlobMetadata metadata = BlobStoreDAO.BlobMetadata.empty()
            .withMetadata(new BlobStoreDAO.BlobMetadataName("name"), new BlobStoreDAO.BlobMetadataValue("value"));

        Mono.from(blobStore.save(TEST_BUCKET_NAME, TEST_BLOB_ID, BlobStoreDAO.BytesBlob.of(data, metadata))).block();

        BlobStoreDAO.BytesBlob blob = Mono.from(blobStore.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block();
        assertThat(blob.payload()).isEqualTo(data);
        assertThat(blob.metadata()).isEqualTo(metadata);
    }

    @Test
    void saveShouldReplaceALargeBlob() {
        byte[] large = randomBytes(3 * CHUNK_SIZE);
        byte[] larger = randomBytes(4 * CHUNK_SIZE + 1);

        Mono.from(blobStore.save(TEST_BUCKET_NAME, TEST_BLOB_ID, BlobStoreDAO.BytesBlob.of(larger))).block();
        Mono.from(blobStore.save(TEST_BUCKET_NAME, TEST_BLOB_ID, BlobStoreDAO.BytesBlob.of(large))).block();

        assertThat(Mono.from(blobStore.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block().payload()).isEqualTo(large);
    }

    /**
     * Encryption gives different bytes each time the same content is saved
     */
    @Test
    void readShouldNotMixTheVersionsOfALargeBlobBeingReplaced() {
        byte[] version1 = filledWith((byte) 1);
        byte[] version2 = filledWith((byte) 2);
        Mono.from(blobStore.save(TEST_BUCKET_NAME, TEST_BLOB_ID, BlobStoreDAO.BytesBlob.of(version1))).block();

        AtomicBoolean reading = new AtomicBoolean(true);
        AtomicInteger replacements = new AtomicInteger();
        AtomicReference<Throwable> writeFailure = new AtomicReference<>();
        Disposable writer = Flux.just(version2, version1)
            .concatMap(data -> Mono.from(blobStore.save(TEST_BUCKET_NAME, TEST_BLOB_ID, BlobStoreDAO.BytesBlob.of(data)))
                .then(Mono.fromCallable(replacements::incrementAndGet)))
            .repeat(reading::get)
            .subscribe(any -> { }, writeFailure::set);
        try {
            Awaitility.await().atMost(Duration.ofMinutes(1))
                .until(() -> replacements.get() > 0 || writeFailure.get() != null);
            for (int i = 0; i < 20; i++) {
                byte[] read = Mono.from(blobStore.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block().payload();
                assertThat(Arrays.equals(read, version1) || Arrays.equals(read, version2)).isTrue();
            }
        } finally {
            reading.set(false);
            Awaitility.await().until(writer::isDisposed);
        }
        assertThat(writeFailure).hasNullValue();
    }

    @Test
    void saveShouldNotLeaveLargeObjectsBehind() {
        Mono.from(blobStore.save(TEST_BUCKET_NAME, TEST_BLOB_ID, BlobStoreDAO.BytesBlob.of(randomBytes(3 * CHUNK_SIZE)))).block();

        assertThat(largeObjectCount()).isZero();
    }

    @Test
    void failedSaveShouldNotLeaveLargeObjectsBehind() {
        BlobId tooLong = new PlainBlobId.Factory().parse("a".repeat(201));

        assertThatThrownBy(() -> Mono.from(blobStore.save(TEST_BUCKET_NAME, tooLong, BlobStoreDAO.BytesBlob.of(randomBytes(3 * CHUNK_SIZE)))).block())
            .isInstanceOf(Exception.class);

        assertThat(largeObjectCount()).isZero();
    }

    private static int largeObjectCount() {
        return postgresExtension.getDefaultPostgresExecutor()
            .executeCount(dsl -> Mono.from(dsl.selectCount().from("pg_largeobject_metadata")))
            .block();
    }

    private static byte[] filledWith(byte value) {
        byte[] data = new byte[5 * CHUNK_SIZE];
        Arrays.fill(data, value);
        return data;
    }

    private static byte[] randomBytes(int size) {
        byte[] data = new byte[size];
        new Random(size).nextBytes(data);
        return data;
    }
}
