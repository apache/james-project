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

package org.apache.james.blob.compaction;

import static org.apache.james.blob.compaction.CompactionFixture.BLOB_ID_FACTORY;
import static org.apache.james.blob.compaction.CompactionFixture.BUCKET;
import static org.apache.james.blob.compaction.CompactionFixture.CLOCK;
import static org.apache.james.blob.compaction.CompactionFixture.GENERATIONS;
import static org.apache.james.blob.compaction.CompactionFixture.TARGET;
import static org.apache.james.blob.compaction.CompactionFixture.blobId;
import static org.apache.james.blob.compaction.CompactionFixture.configuration;
import static org.apache.james.blob.compaction.CompactionFixture.countObjects;
import static org.apache.james.blob.compaction.CompactionFixture.isSlotAddress;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.IntStream;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO.BlobMetadata;
import org.apache.james.blob.api.BlobStoreDAO.BlobMetadataName;
import org.apache.james.blob.api.BlobStoreDAO.BlobMetadataValue;
import org.apache.james.blob.api.BlobStoreDAO.BytesBlob;
import org.apache.james.blob.api.ChunkMarker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

class InitialCompactionTest {
    private static final CompactionConfiguration CONFIGURATION = configuration(1024, 256, 0.5, 512);

    private CompactionFixture.FaultyStore store;
    private InMemoryReferences references;
    private ChunkedBlobStoreDAO reader;
    private InitialCompaction testee;

    @BeforeEach
    void setUp() {
        store = new CompactionFixture.FaultyStore();
        references = new InMemoryReferences();
        reader = new ChunkedBlobStoreDAO(store, BLOB_ID_FACTORY);
        testee = new InitialCompaction(store, BLOB_ID_FACTORY, references, GENERATIONS, CLOCK, CONFIGURATION, Retry.max(0));
    }

    @Test
    void shouldPackReferencedBlobsIntoOneChunk() {
        BytesBlob withMetadata = BytesBlob.of("first".getBytes(StandardCharsets.UTF_8),
            BlobMetadata.empty().withMetadata(new BlobMetadataName("origin"), new BlobMetadataValue("first")));
        saveReferenced("a", withMetadata);
        saveReferenced("b", blob("second"));
        saveReferenced("c", blob("third"));

        InitialCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result).isEqualTo(new InitialCompaction.Result(3, 3, 1, 0));
        assertThat(references.rows().values()).allMatch(CompactionFixture::isSlotAddress);
        assertThat(read("a")).isEqualTo(withMetadata);
        assertThat(read("b")).isEqualTo(blob("second"));
        assertThat(read("c")).isEqualTo(blob("third"));
    }

    @Test
    void shouldReplaceEveryReferenceToADeduplicatedBlob() {
        saveReferenced("a", blob("shared"));
        references.reference("other row", blobId("a"));
        saveReferenced("b", blob("second"));

        testee.compact(TARGET).block();

        assertThat(references.rows().get("other row")).isEqualTo(references.rows().get("a"));
        assertThat(isSlotAddress(references.rows().get("other row"))).isTrue();
    }

    @Test
    void shouldLeavePackedBlobsToTheGarbageCollector() {
        saveReferenced("a", blob("first"));
        saveReferenced("b", blob("second"));

        testee.compact(TARGET).block();

        assertThat(Mono.from(store.readBytes(BUCKET, blobId("a"))).block()).isEqualTo(blob("first"));
        assertThat(Mono.from(store.readBytes(BUCKET, blobId("b"))).block()).isEqualTo(blob("second"));
    }

    @Test
    void shouldNotPackUnreferencedBlobs() {
        saveReferenced("a", blob("first"));
        saveReferenced("b", blob("second"));
        save(blobId("unreferenced"), blob("unreferenced"));

        InitialCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result.packedBlobs()).isEqualTo(2);
    }

    @Test
    void shouldNotPackBlobsLargerThanTheMaximalPackableSize() {
        saveReferenced("a", blob("first"));
        saveReferenced("b", blob("second"));
        saveReferenced("large", BytesBlob.of(new byte[300]));

        InitialCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result.packedBlobs()).isEqualTo(2);
        assertThat(references.rows().get("large")).isEqualTo(blobId("large"));
    }

    @Test
    void packableSizeShouldAccountForMetadata() {
        saveReferenced("a", blob("first"));
        saveReferenced("b", blob("second"));
        byte[] payload = new byte[256 - ChunkFormat.MIN_SLOT_SIZE];
        saveReferenced("exact fit", BytesBlob.of(payload));
        saveReferenced("with metadata", BytesBlob.of(payload,
            BlobMetadata.empty().withMetadata(new BlobMetadataName("origin"), new BlobMetadataValue("x"))));

        testee.compact(TARGET).block();

        assertThat(isSlotAddress(references.rows().get("exact fit"))).isTrue();
        assertThat(references.rows().get("with metadata")).isEqualTo(blobId("with metadata"));
    }

    @Test
    void shouldPackEmptyBlobs() {
        saveReferenced("a", blob(""));
        saveReferenced("b", blob("second"));

        testee.compact(TARGET).block();

        assertThat(read("a")).isEqualTo(blob(""));
    }

    @Test
    void shouldNotPackASingleBlob() {
        saveReferenced("a", blob("alone"));

        InitialCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result).isEqualTo(new InitialCompaction.Result(1, 0, 0, 0));
        assertThat(references.rows().get("a")).isEqualTo(blobId("a"));
    }

    @Test
    void shouldOnlyPackTheTargetGeneration() {
        saveReferenced("a", blob("first"));
        saveReferenced("b", blob("second"));
        BlobId otherGeneration = BLOB_ID_FACTORY.parse("1_690_c");
        BlobId otherFamily = BLOB_ID_FACTORY.parse("2_689_d");
        BlobId withoutGeneration = BLOB_ID_FACTORY.parse("e");
        for (BlobId blobId : new BlobId[] {otherGeneration, otherFamily, withoutGeneration}) {
            save(blobId, blob(blobId.asString()));
            references.reference(blobId.asString(), blobId);
        }

        InitialCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result.packedBlobs()).isEqualTo(2);
        assertThat(references.rows()).containsEntry(otherGeneration.asString(), otherGeneration)
            .containsEntry(otherFamily.asString(), otherFamily)
            .containsEntry(withoutGeneration.asString(), withoutGeneration);
    }

    @Test
    void shouldPackTheMinIOLayout() {
        BlobId.Factory minio = FuzzedBlobIds.MINIO;
        InitialCompaction minioCompaction = new InitialCompaction(store, minio, references, GENERATIONS, CLOCK, CONFIGURATION);
        BlobId first = minio.parse("1/689/a");
        BlobId second = minio.parse("1/689/b");
        save(first, blob("first"));
        save(second, blob("second"));
        references.reference("a", first);
        references.reference("b", second);

        minioCompaction.compact(TARGET).block();

        assertThat(references.rows().get("a").asString()).startsWith("1/689/chunk/");
        assertThat(Mono.from(new ChunkedBlobStoreDAO(store, minio).readBytes(BUCKET, references.rows().get("a"))).block())
            .isEqualTo(blob("first"));
    }

    @Test
    void chunksShouldNotExceedTheTargetSize() {
        IntStream.range(0, 30).forEach(i -> saveReferenced("blob" + i, BytesBlob.of(new byte[100 + i])));

        InitialCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result.packedBlobs()).isEqualTo(30);
        assertThat(result.chunksWritten()).isGreaterThan(1);
        assertThat(chunkSizes()).allMatch(size -> size <= CONFIGURATION.chunkTargetSize());
        IntStream.range(0, 30).forEach(i -> assertThat(read("blob" + i)).isEqualTo(BytesBlob.of(new byte[100 + i])));
    }

    @Test
    void shouldRefuseAnActiveGeneration() {
        long currentGeneration = CLOCK.instant().getEpochSecond() / GENERATIONS.getDuration().toSeconds();
        CompactionTarget active = new CompactionTarget(BUCKET, GENERATIONS.getFamily(), currentGeneration - 1);

        assertThatThrownBy(() -> testee.compact(active).block()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failedReplacementShouldLeaveTheReferenceOnTheStandaloneBlob() {
        saveReferenced("a", blob("first"));
        saveReferenced("b", blob("second"));
        saveReferenced("c", blob("third"));
        references.failReplacementsOf(blobId("b")::equals);

        InitialCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result.failedReferenceUpdates()).isEqualTo(1);
        assertThat(references.rows().get("b")).isEqualTo(blobId("b"));
        assertThat(read("b")).isEqualTo(blob("second"));
        assertThat(isSlotAddress(references.rows().get("c"))).isTrue();
    }

    @Test
    void failedChunkSaveShouldLeaveReferencesUntouched() {
        saveReferenced("a", blob("first"));
        saveReferenced("b", blob("second"));
        store.failSavesOf(ChunkMarker::isChunkId);

        assertThatThrownBy(() -> testee.compact(TARGET).block()).hasMessageContaining("Injected failure");

        assertThat(references.rows()).containsEntry("a", blobId("a")).containsEntry("b", blobId("b"));
    }

    @Test
    void shouldCleanUpTheUpdater() {
        saveReferenced("a", blob("first"));
        saveReferenced("b", blob("second"));
        testee.compact(TARGET).block();
        store.failSavesOf(ChunkMarker::isChunkId);
        saveReferenced("c", blob("third"));
        saveReferenced("d", blob("fourth"));

        assertThatThrownBy(() -> testee.compact(TARGET).block()).hasMessageContaining("Injected failure");

        assertThat(references.openUpdaters()).isZero();
    }

    @Test
    void runningAgainShouldNotPackAnything() {
        saveReferenced("a", blob("first"));
        saveReferenced("b", blob("second"));
        testee.compact(TARGET).block();

        InitialCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result).isEqualTo(new InitialCompaction.Result(0, 0, 0, 0));
        assertThat(countObjects(store, ChunkMarker::isChunkId)).isEqualTo(1);
    }

    private List<Long> chunkSizes() {
        return Flux.from(store.listBlobs(BUCKET))
            .filter(ChunkMarker::isChunkId)
            .flatMap(chunk -> store.readBytes(BUCKET, chunk))
            .map(chunk -> (long) chunk.payload().length)
            .collectList()
            .block();
    }

    private BytesBlob read(String row) {
        return Mono.from(reader.readBytes(BUCKET, references.rows().get(row))).block();
    }

    private void saveReferenced(String hash, BytesBlob blob) {
        save(blobId(hash), blob);
        references.reference(hash, blobId(hash));
    }

    private void save(BlobId blobId, BytesBlob blob) {
        Mono.from(store.save(BUCKET, blobId, blob)).block();
    }

    private static BytesBlob blob(String payload) {
        return BytesBlob.of(payload.getBytes(StandardCharsets.UTF_8));
    }
}
