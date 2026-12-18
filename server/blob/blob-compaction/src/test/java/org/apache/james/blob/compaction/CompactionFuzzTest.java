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

import static org.apache.james.blob.compaction.CompactionFixture.BUCKET;
import static org.apache.james.blob.compaction.CompactionFixture.CLOCK;
import static org.apache.james.blob.compaction.CompactionFixture.GENERATIONS;
import static org.apache.james.blob.compaction.CompactionFixture.TARGET;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO.BlobMetadata;
import org.apache.james.blob.api.BlobStoreDAO.BlobMetadataName;
import org.apache.james.blob.api.BlobStoreDAO.BlobMetadataValue;
import org.apache.james.blob.api.BlobStoreDAO.BytesBlob;
import org.apache.james.blob.api.ChunkMarker;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.google.common.collect.ImmutableSet;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * Property-based test of the compaction algorithms. A generation of blobs, some shared by several references, some
 * also referenced from outside the updater's scope, goes through a random sequence of reference deletions, under
 * profiles from none to most, initial compactions, re-compactions and garbage collections. Each compaction draws its
 * own tuning and may face failing reference updates or chunk writes.
 *
 * <p>After every step, every reference reads back its original content. Once deletions stop, compaction and garbage
 * collection reach a fixed point within a few cycles, never touch other generations, and leave a predictable layout:
 * no unreferenced object, no chunk whose dead ratio reaches the threshold, at most one small chunk and at most one
 * packable blob left standalone.</p>
 *
 * <p>Normal builds replay scenarios generated from fixed seeds; fuzz with
 * {@code JAZZER_FUZZ=1 mvn -pl server/blob/blob-compaction test -Dtest=CompactionFuzzTest}.</p>
 */
class CompactionFuzzTest {
    private static final long CHUNK_TARGET_SIZE = 2048;
    private static final long MAX_PACKABLE_SIZE = 512;
    private static final int MAX_PAYLOAD = 700;
    private static final int MAX_CYCLES = 10;
    private static final CompactionConfiguration FINAL_CONFIGURATION = configuration(0.5, 1024);
    private static final int GENERATED_SCENARIOS = 200;

    static LongStream seeds() {
        return LongStream.range(0, GENERATED_SCENARIOS);
    }

    @ParameterizedTest
    @MethodSource("seeds")
    void compactionShouldKeepReferencesReadableAndConvergeOnGeneratedScenarios(long seed) {
        compactionShouldKeepReferencesReadableAndConverge(new SeededDataProvider(seed));
    }

    @FuzzTest(maxDuration = "600s")
    void compactionShouldKeepReferencesReadableAndConverge(FuzzedDataProvider data) {
        Model model = new Model(data.pickValue(List.of(FuzzedBlobIds.GENERATION_AWARE, FuzzedBlobIds.MINIO)));
        int blobCount = data.consumeInt(0, 40);
        for (int i = 0; i < blobCount; i++) {
            model.addBlob(data, i);
        }
        Set<String> otherGenerations = model.objectsOutsideTheTarget();

        int steps = data.consumeInt(0, 20);
        for (int step = 0; step < steps; step++) {
            switch (data.consumeInt(0, 3)) {
                case 0 -> model.deleteReferences(data.consumeInt(0, 100), data);
                case 1 -> model.initialCompaction(randomConfiguration(data), data);
                case 2 -> model.reCompaction(randomConfiguration(data), data);
                default -> model.collectGarbage();
            }
            model.assertReferencesAreReadable();
        }

        model.converge();

        model.assertReferencesAreReadable();
        model.assertFixedPointLayout();
        assertThat(model.objectsOutsideTheTarget()).isEqualTo(otherGenerations);
    }

    private static CompactionConfiguration randomConfiguration(FuzzedDataProvider data) {
        double deadRatio = 0.05 + 0.95 * data.consumeProbabilityDouble();
        long smallChunkSize = data.consumeLong(ChunkFormat.EMPTY_CHUNK_SIZE, CHUNK_TARGET_SIZE - MAX_PACKABLE_SIZE - ChunkFormat.FOOTER_ENTRY_SIZE);
        return configuration(deadRatio, smallChunkSize);
    }

    private static CompactionConfiguration configuration(double deadRatio, long smallChunkSize) {
        return CompactionFixture.configuration(CHUNK_TARGET_SIZE, MAX_PACKABLE_SIZE, deadRatio, smallChunkSize);
    }

    private static class Model {
        private final BlobId.Factory blobIdFactory;
        private final CompactionFixture.FaultyStore store = new CompactionFixture.FaultyStore();
        // Rows of the store the updater manages, and rows of another store referencing the same blobs.
        private final InMemoryReferences mailbox = new InMemoryReferences();
        private final Map<String, BlobId> external = new HashMap<>();
        private final Map<String, BytesBlob> expected = new HashMap<>();
        private final ChunkedBlobStoreDAO reader;

        private Model(BlobId.Factory blobIdFactory) {
            this.blobIdFactory = blobIdFactory;
            this.reader = new ChunkedBlobStoreDAO(store, blobIdFactory);
        }

        private void addBlob(FuzzedDataProvider data, int index) {
            boolean inTarget = data.consumeProbabilityDouble() < 0.9;
            BlobId blobId = blobIdFactory.parse(inTarget ? id("1", "689", "blob" + index) : id(data.pickValue(List.of("1", "2")), "690", "blob" + index));
            BytesBlob blob = blob(data);
            Mono.from(store.save(BUCKET, blobId, blob)).block();

            int mailboxRows = data.consumeInt(0, 3);
            for (int row = 0; row < mailboxRows; row++) {
                String name = "mailbox-" + index + "-" + row;
                mailbox.reference(name, blobId);
                expected.put(name, blob);
            }
            if (data.consumeProbabilityDouble() < 0.2) {
                external.put("external-" + index, blobId);
                expected.put("external-" + index, blob);
            }
        }

        private String id(String family, String generation, String hash) {
            String separator = blobIdFactory == FuzzedBlobIds.MINIO ? "/" : "_";
            return family + separator + generation + separator + hash;
        }

        private static BytesBlob blob(FuzzedDataProvider data) {
            byte[] payload = data.consumeBytes(data.consumeInt(0, MAX_PAYLOAD));
            if (data.consumeBoolean()) {
                return BytesBlob.of(payload, BlobMetadata.empty().withMetadata(new BlobMetadataName("origin"), new BlobMetadataValue("fuzz")));
            }
            return BytesBlob.of(payload);
        }

        private void deleteReferences(int percent, FuzzedDataProvider data) {
            mailbox.rows().keySet().stream().sorted().toList().forEach(row -> {
                if (data.consumeInt(0, 99) < percent) {
                    mailbox.remove(row);
                    expected.remove(row);
                }
            });
            if (data.consumeBoolean()) {
                external.keySet().stream().sorted().toList().forEach(row -> {
                    if (data.consumeInt(0, 99) < percent) {
                        external.remove(row);
                        expected.remove(row);
                    }
                });
            }
        }

        private void initialCompaction(CompactionConfiguration configuration, FuzzedDataProvider data) {
            injectFailures(data);
            runIgnoringInjectedFailures(new InitialCompaction(store, blobIdFactory, mailbox, GENERATIONS, CLOCK, configuration, Retry.max(0))
                .compact(TARGET).then());
        }

        private void reCompaction(CompactionConfiguration configuration, FuzzedDataProvider data) {
            injectFailures(data);
            runIgnoringInjectedFailures(new ReCompaction(store, blobIdFactory, mailbox, GENERATIONS, CLOCK, configuration, Retry.max(0))
                .compact(TARGET).then());
        }

        private void injectFailures(FuzzedDataProvider data) {
            int replacementModulo = data.consumeInt(0, 5);
            mailbox.failReplacementsOf(blobId -> replacementModulo > 1 && Math.floorMod(blobId.asString().hashCode(), replacementModulo) == 0);
            int saveModulo = data.consumeInt(0, 5);
            store.failSavesOf(blobId -> saveModulo > 1 && ChunkMarker.isChunkId(blobId) && Math.floorMod(blobId.asString().hashCode(), saveModulo) == 0);
        }

        private void runIgnoringInjectedFailures(Mono<Void> compaction) {
            try {
                compaction.block();
            } catch (IllegalStateException e) {
                assertThat(e).hasMessageContaining("Injected failure");
            } finally {
                mailbox.failReplacementsOf(any -> false);
                store.failSavesOf(any -> false);
            }
            assertThat(mailbox.openUpdaters()).isZero();
        }

        /** Deletes the standalone blobs of the target generation no row references, like the garbage collector. */
        private void collectGarbage() {
            Set<BlobId> referenced = ImmutableSet.<BlobId>builder()
                .addAll(mailbox.rows().values())
                .addAll(external.values())
                .build();
            objects().stream()
                .filter(blobId -> TARGET.contains(blobId) && !ChunkMarker.isChunkId(blobId) && !referenced.contains(blobId))
                .forEach(blobId -> Mono.from(store.delete(BUCKET, blobId)).block());
        }

        private void converge() {
            for (int cycle = 0; cycle < MAX_CYCLES; cycle++) {
                Set<BlobId> objects = objects();
                Map<String, BlobId> rows = mailbox.rows();
                new InitialCompaction(store, blobIdFactory, mailbox, GENERATIONS, CLOCK, FINAL_CONFIGURATION).compact(TARGET).block();
                collectGarbage();
                new ReCompaction(store, blobIdFactory, mailbox, GENERATIONS, CLOCK, FINAL_CONFIGURATION).compact(TARGET).block();
                if (objects().equals(objects) && mailbox.rows().equals(rows)) {
                    return;
                }
            }
            throw new AssertionError("No fixed point after " + MAX_CYCLES + " cycles");
        }

        private void assertReferencesAreReadable() {
            Map<String, BlobId> rows = new HashMap<>(mailbox.rows());
            rows.putAll(external);
            assertThat(rows.keySet()).isEqualTo(expected.keySet());
            rows.forEach((row, blobId) -> assertThat(Mono.from(reader.readBytes(BUCKET, blobId)).block())
                .as("Reference %s to %s", row, blobId.asString())
                .isEqualTo(expected.get(row)));
        }

        private void assertFixedPointLayout() {
            Set<BlobId> referenced = ImmutableSet.<BlobId>builder().addAll(mailbox.rows().values()).addAll(external.values()).build();
            Set<String> liveSlots = mailbox.rows().values().stream().map(BlobId::asString).collect(Collectors.toSet());
            List<BlobId> targetObjects = objects().stream().filter(TARGET::contains).toList();

            List<ChunkFooter> footers = targetObjects.stream().filter(ChunkMarker::isChunkId)
                .map(chunk -> {
                    ChunkFooter footer = ChunkFooterReader.read(store, BUCKET, chunk).block();
                    long slotBytes = footer.slots().stream().mapToLong(SlotLocation::length).sum();
                    long liveBytes = footer.slots().stream()
                        .filter(location -> liveSlots.contains(new SlotAddress(chunk, location).asBlobId(blobIdFactory).asString()))
                        .mapToLong(SlotLocation::length).sum();
                    assertThat(liveBytes).as("Live bytes of %s", chunk.asString()).isPositive();
                    assertThat((double) (slotBytes - liveBytes)).as("Dead bytes of %s", chunk.asString())
                        .isLessThan(FINAL_CONFIGURATION.reCompactionDeadRatio() * slotBytes);
                    return footer;
                })
                .toList();
            assertThat(footers.stream().filter(footer -> ChunkFooterReader.chunkSize(footer) < FINAL_CONFIGURATION.smallChunkSize()))
                .as("Small chunks").hasSizeLessThanOrEqualTo(1);

            List<BlobId> standalone = targetObjects.stream().filter(blobId -> !ChunkMarker.isChunkId(blobId)).toList();
            assertThat(standalone).as("Unreferenced standalone blobs").allMatch(referenced::contains);
            assertThat(standalone.stream()
                    .filter(mailbox.rows().values()::contains)
                    .filter(blobId -> ChunkWriter.encodedSlotSize(Mono.from(store.readBytes(BUCKET, blobId)).block()) <= MAX_PACKABLE_SIZE))
                .as("Packable blobs left standalone").hasSizeLessThanOrEqualTo(1);
        }

        private Set<String> objectsOutsideTheTarget() {
            return objects().stream().filter(blobId -> !TARGET.contains(blobId)).map(BlobId::asString).collect(Collectors.toSet());
        }

        private Set<BlobId> objects() {
            return Flux.from(store.listBlobs(BUCKET)).collect(Collectors.toSet()).block();
        }
    }
}
