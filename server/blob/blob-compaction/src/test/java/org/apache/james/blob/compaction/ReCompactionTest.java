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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO.BytesBlob;
import org.apache.james.blob.api.ChunkMarker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

class ReCompactionTest {
    // Chunks of four 150 bytes blobs exceed the small chunk size.
    private static final CompactionConfiguration CONFIGURATION = configuration(1024, 256, 0.5, 512);

    private CompactionFixture.FaultyStore store;
    private InMemoryReferences references;
    private InitialCompaction initialCompaction;
    private ReCompaction testee;

    @BeforeEach
    void setUp() {
        store = new CompactionFixture.FaultyStore();
        references = new InMemoryReferences();
        initialCompaction = new InitialCompaction(store, BLOB_ID_FACTORY, references, GENERATIONS, CLOCK, CONFIGURATION, Retry.max(0));
        testee = new ReCompaction(store, BLOB_ID_FACTORY, references, GENERATIONS, CLOCK, CONFIGURATION, Retry.max(0));
    }

    @Test
    void shouldDeleteChunksWithoutReferencedSlots() {
        BlobId chunk = packChunk("a", "b", "c", "d");
        List.of("a", "b", "c", "d").forEach(references::remove);

        ReCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result).isEqualTo(new ReCompaction.Result(1, 1, 0, 0, 0, 0));
        assertThat(chunks()).doesNotContain(chunk);
    }

    @Test
    void shouldMoveTheLiveSlotsOfMostlyDeadChunks() {
        BlobId chunk = packChunk("a", "b", "c", "d");
        List.of("a", "b", "c").forEach(references::remove);

        ReCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result).isEqualTo(new ReCompaction.Result(1, 0, 0, 1, 1, 0));
        assertThat(SlotAddress.parse(references.rows().get("d"), BLOB_ID_FACTORY).get().chunk()).isNotEqualTo(chunk);
        assertThat(read("d")).isEqualTo(content("d"));
    }

    @Test
    void shouldDeleteAChunkOnlyOnceItsSlotsWereMovedByAPreviousRun() {
        BlobId chunk = packChunk("a", "b", "c", "d");
        List.of("a", "b", "c").forEach(references::remove);

        testee.compact(TARGET).block();
        assertThat(chunks()).contains(chunk);

        ReCompaction.Result result = testee.compact(TARGET).block();
        assertThat(result.deletedChunks()).isEqualTo(1);
        assertThat(chunks()).doesNotContain(chunk);
        assertThat(read("d")).isEqualTo(content("d"));
    }

    @Test
    void shouldKeepChunksBelowTheDeadRatio() {
        BlobId chunk = packChunk("a", "b", "c", "d");
        references.remove("a");

        ReCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result).isEqualTo(new ReCompaction.Result(1, 0, 0, 0, 0, 0));
        assertThat(chunks()).containsExactly(chunk);
    }

    @Test
    void shouldMergeSmallChunks() {
        BlobId first = packChunk("a", "b");
        BlobId second = packChunk("c", "d");

        ReCompaction.Result result = testee.compact(TARGET).block();
        assertThat(result.movedSlots()).isEqualTo(4);
        assertThat(result.chunksWritten()).isEqualTo(1);

        testee.compact(TARGET).block();
        assertThat(chunks()).hasSize(1).doesNotContain(first, second);
        List.of("a", "b", "c", "d").forEach(row -> assertThat(read(row)).isEqualTo(content(row)));
    }

    @Test
    void shouldNotRewriteALoneSmallChunkWithoutDeadSlots() {
        BlobId chunk = packChunk("a", "b");

        ReCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result).isEqualTo(new ReCompaction.Result(1, 0, 0, 0, 0, 0));
        assertThat(chunks()).containsExactly(chunk);
    }

    @Test
    void shouldSkipUnreadableChunks() {
        BlobId unreadable = ChunkIds.newChunk(blobId("sample"), BLOB_ID_FACTORY);
        Mono.from(store.save(BUCKET, unreadable, BytesBlob.of("not a chunk"))).block();

        ReCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result.unreadableChunks()).isEqualTo(1);
        assertThat(chunks()).containsExactly(unreadable);
    }

    @Test
    void shouldKeepChunksWhoseReferencesCouldNotBeMoved() {
        BlobId chunk = packChunk("a", "b", "c", "d");
        List.of("a", "b").forEach(references::remove);
        BlobId stuck = references.rows().get("c");
        references.failReplacementsOf(stuck::equals);

        ReCompaction.Result first = testee.compact(TARGET).block();
        testee.compact(TARGET).block();

        assertThat(first.failedReferenceUpdates()).isEqualTo(1);
        assertThat(references.rows().get("c")).isEqualTo(stuck);
        assertThat(chunks()).contains(chunk);
        assertThat(read("c")).isEqualTo(content("c"));
        assertThat(read("d")).isEqualTo(content("d"));
    }

    @Test
    void shouldNotTouchOtherGenerations() {
        packChunk("a", "b", "c", "d");
        BlobId otherGeneration = ChunkIds.newChunk(BLOB_ID_FACTORY.parse("1_690_sample"), BLOB_ID_FACTORY);
        Mono.from(store.save(BUCKET, otherGeneration, BytesBlob.of("unreferenced"))).block();
        List.of("a", "b", "c", "d").forEach(references::remove);

        testee.compact(TARGET).block();

        assertThat(chunks()).containsExactly(otherGeneration);
    }

    @Test
    void shouldRefuseAnActiveGeneration() {
        long currentGeneration = CLOCK.instant().getEpochSecond() / GENERATIONS.getDuration().toSeconds();
        CompactionTarget active = new CompactionTarget(BUCKET, GENERATIONS.getFamily(), currentGeneration);

        assertThatThrownBy(() -> testee.compact(active).block()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldCleanUpTheUpdater() {
        packChunk("a", "b", "c", "d");
        List.of("a", "b", "c").forEach(references::remove);
        store.failSavesOf(ChunkMarker::isChunkId);

        assertThatThrownBy(() -> testee.compact(TARGET).block()).hasMessageContaining("Injected failure");

        assertThat(references.openUpdaters()).isZero();
    }

    @Test
    void shouldReachAFixedPoint() {
        packChunk("a", "b", "c", "d");
        packChunk("e", "f");
        packChunk("g", "h", "i", "j");
        List.of("a", "b", "c", "g").forEach(references::remove);

        testee.compact(TARGET).block();
        testee.compact(TARGET).block();
        Set<BlobId> chunks = chunks();
        ReCompaction.Result result = testee.compact(TARGET).block();

        assertThat(result.deletedChunks() + result.chunksWritten()).isZero();
        assertThat(chunks()).isEqualTo(chunks);
        List.of("d", "e", "f", "h", "i", "j").forEach(row -> assertThat(read(row)).isEqualTo(content(row)));
    }

    @Test
    void shouldNotDeleteChunksWrittenByTheSamePass() {
        List<String> rows = IntStream.rangeClosed('a', 'z').mapToObj(c -> String.valueOf((char) c)).toList();
        for (int i = 0; i < rows.size(); i += 2) {
            packChunk(rows.get(i), rows.get(i + 1));
        }
        store.listLive();

        testee.compact(TARGET).block();

        rows.forEach(row -> assertThat(read(row)).isEqualTo(content(row)));
    }

    /** Packs fresh blobs of 150 bytes into one chunk. */
    private BlobId packChunk(String... rows) {
        Set<BlobId> before = chunks();
        for (String row : rows) {
            Mono.from(store.save(BUCKET, blobId(row), content(row))).block();
            references.reference(row, blobId(row));
        }
        initialCompaction.compact(TARGET).block();
        Set<BlobId> written = chunks();
        written.removeAll(before);
        assertThat(written).hasSize(1);
        return written.iterator().next();
    }

    private Set<BlobId> chunks() {
        return Flux.from(store.listBlobs(BUCKET)).filter(ChunkMarker::isChunkId).collect(Collectors.toSet()).block();
    }

    private BytesBlob read(String row) {
        return Mono.from(new ChunkedBlobStoreDAO(store, BLOB_ID_FACTORY).readBytes(BUCKET, references.rows().get(row))).block();
    }

    private static BytesBlob content(String row) {
        return BytesBlob.of(row.repeat(150));
    }
}
