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

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO.BytesBlob;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.ChunkMarker;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.apache.james.task.Task;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

class CompactionTaskDetailsTest {
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        private MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        private void advance(Duration duration) {
            now.updateAndGet(current -> current.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    @Test
    void initialCompactionTaskShouldExposeLiveCountersAndAdvancingTimestamp() throws Exception {
        CountDownLatch secondChunkReached = new CountDownLatch(1);
        Sinks.One<Void> releaseSecondChunk = Sinks.one();
        AtomicInteger chunkSaves = new AtomicInteger();

        MemoryBlobStoreDAO store = new MemoryBlobStoreDAO() {
            @Override
            public Mono<Void> save(BucketName bucketName, BlobId blobId, BytesBlob blob) {
                if (ChunkMarker.isChunkId(blobId) && chunkSaves.incrementAndGet() == 2) {
                    secondChunkReached.countDown();
                    return releaseSecondChunk.asMono().then(super.save(bucketName, blobId, blob));
                }
                return super.save(bucketName, blobId, blob);
            }
        };
        InMemoryReferences references = new InMemoryReferences();
        seedFourPackableBlobs(store, references);

        // Two ~100-byte payloads fit per chunk; four blobs produce two chunks.
        InitialCompaction compaction = new InitialCompaction(store, BLOB_ID_FACTORY, references, GENERATIONS, CLOCK,
            configuration(300, 150, 0.5, 100));
        MutableClock taskClock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        InitialBlobCompactionTask task = new InitialBlobCompactionTask(compaction, TARGET, taskClock);

        InitialBlobCompactionTask.Details before = (InitialBlobCompactionTask.Details) task.details().orElseThrow();
        assertThat(before.timestamp()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));

        Mono<Task.Result> running = task.runAsync().subscribeOn(Schedulers.boundedElastic()).cache();
        running.subscribe();

        assertThat(secondChunkReached.await(5, TimeUnit.SECONDS)).isTrue();
        taskClock.advance(Duration.ofMinutes(5));

        InitialBlobCompactionTask.Details inFlight = (InitialBlobCompactionTask.Details) task.details().orElseThrow();
        assertThat(inFlight.result().chunksWritten()).isEqualTo(1);
        assertThat(inFlight.result().packedBlobs()).isEqualTo(2);
        assertThat(inFlight.result().packableBlobs()).isGreaterThanOrEqualTo(2);
        assertThat(inFlight.timestamp()).isEqualTo(Instant.parse("2026-01-01T00:05:00Z"));

        releaseSecondChunk.tryEmitEmpty();
        assertThat(running.block(Duration.ofSeconds(5))).isEqualTo(Task.Result.COMPLETED);

        taskClock.advance(Duration.ofMinutes(1));
        InitialBlobCompactionTask.Details finished = (InitialBlobCompactionTask.Details) task.details().orElseThrow();
        assertThat(finished.result().chunksWritten()).isEqualTo(2);
        assertThat(finished.result().packedBlobs()).isEqualTo(4);
        assertThat(finished.timestamp()).isEqualTo(Instant.parse("2026-01-01T00:06:00Z"));
    }

    @Test
    void initialCompactionTaskShouldRetainProgressCountersOnFailure() {
        AtomicInteger chunkSaves = new AtomicInteger();
        MemoryBlobStoreDAO store = new MemoryBlobStoreDAO() {
            @Override
            public Mono<Void> save(BucketName bucketName, BlobId blobId, BytesBlob blob) {
                if (ChunkMarker.isChunkId(blobId) && chunkSaves.incrementAndGet() == 2) {
                    return Mono.error(new RuntimeException("simulated S3 error"));
                }
                return super.save(bucketName, blobId, blob);
            }
        };
        InMemoryReferences references = new InMemoryReferences();
        seedFourPackableBlobs(store, references);

        InitialCompaction compaction = new InitialCompaction(store, BLOB_ID_FACTORY, references, GENERATIONS, CLOCK,
            configuration(300, 150, 0.5, 100));
        InitialBlobCompactionTask task = new InitialBlobCompactionTask(compaction, TARGET);

        assertThat(task.runAsync().block()).isEqualTo(Task.Result.PARTIAL);

        InitialBlobCompactionTask.Details afterFailure = (InitialBlobCompactionTask.Details) task.details().orElseThrow();
        assertThat(afterFailure.result().chunksWritten()).isEqualTo(1);
        assertThat(afterFailure.result().packedBlobs()).isEqualTo(2);
    }

    @Test
    void reCompactionTaskShouldExposeAdvancingTimestampAndRetainCountersOnFailure() {
        AtomicInteger deletes = new AtomicInteger();
        MemoryBlobStoreDAO store = new MemoryBlobStoreDAO() {
            @Override
            public Mono<Void> delete(BucketName bucketName, BlobId blobId) {
                if (deletes.incrementAndGet() == 2) {
                    return Mono.error(new RuntimeException("simulated delete error"));
                }
                return super.delete(bucketName, blobId);
            }
        };
        saveUnreferencedChunk(store, blobId("chunk1"));
        saveUnreferencedChunk(store, blobId("chunk2"));

        InMemoryReferences references = new InMemoryReferences();
        ReCompaction compaction = new ReCompaction(store, BLOB_ID_FACTORY, references, GENERATIONS, CLOCK,
            configuration(300, 150, 0.5, 100));
        MutableClock taskClock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        BlobReCompactionTask task = new BlobReCompactionTask(compaction, TARGET, taskClock);

        assertThat(task.runAsync().block()).isEqualTo(Task.Result.PARTIAL);

        taskClock.advance(Duration.ofMinutes(3));
        BlobReCompactionTask.Details afterFailure = (BlobReCompactionTask.Details) task.details().orElseThrow();
        assertThat(afterFailure.result().inspectedChunks()).isEqualTo(2);
        assertThat(afterFailure.result().deletedChunks()).isEqualTo(1);
        assertThat(afterFailure.timestamp()).isEqualTo(Instant.parse("2026-01-01T00:03:00Z"));
    }

    private static void seedFourPackableBlobs(MemoryBlobStoreDAO store, InMemoryReferences references) {
        byte[] payload = "x".repeat(80).getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 4; i++) {
            BlobId id = blobId("blob" + i);
            Mono.from(store.save(BUCKET, id, BytesBlob.of(payload))).block();
            references.reference("ref" + i, id);
        }
    }

    private static void saveUnreferencedChunk(MemoryBlobStoreDAO store, BlobId seed) {
        BlobId chunkId = ChunkIds.newChunk(seed, BLOB_ID_FACTORY);
        ChunkWriter writer = new ChunkWriter();
        writer.addSlot(BytesBlob.of("dead".getBytes(StandardCharsets.UTF_8)));
        Mono.from(store.save(BUCKET, chunkId, BytesBlob.of(writer.finish()))).block();
    }
}
