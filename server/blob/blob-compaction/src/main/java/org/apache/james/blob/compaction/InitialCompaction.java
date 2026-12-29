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

import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobIdUpdater;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BlobStoreDAO.BytesBlob;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.ChunkMarker;
import org.apache.james.blob.api.ObjectNotFoundException;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;

import com.google.common.annotations.VisibleForTesting;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * Packs the small standalone blobs of a generation into chunks.
 *
 * <p>A blob is packed only if a reference to it is observed while preparing the {@link BlobIdUpdater}: compaction
 * never resurrects unreferenced blobs. References are then replaced by slot addresses. The packed blobs are not
 * deleted: other stores, outside the updater's scope, may reference the same deduplicated blob, so deleting them is
 * left to the garbage collector, which accounts for every reference source.</p>
 *
 * <p>Only generations the garbage collector considers inactive can be compacted: deduplicated saves can no longer
 * reference their blobs. Passes over the same generation, initial compaction and re-compaction alike, must not run
 * concurrently.</p>
 *
 * <p>{@code store} is the storage below {@link ChunkedBlobStoreDAO} and the encoding decorators: blobs are packed with
 * the bytes and metadata they are stored with.</p>
 */
public class InitialCompaction {
    public record Result(long packableBlobs, long packedBlobs, long chunksWritten, long failedReferenceUpdates) {
    }

    static final class Counters {
        private final AtomicLong packableBlobs = new AtomicLong();
        private final AtomicLong packedBlobs = new AtomicLong();
        private final AtomicLong chunksWritten = new AtomicLong();
        private final AtomicLong failedReferenceUpdates = new AtomicLong();

        private void record(ChunkPacker.Packing packing) {
            packedBlobs.addAndGet(packing.slots());
            chunksWritten.incrementAndGet();
            failedReferenceUpdates.addAndGet(packing.failedReplacements());
        }

        Result result() {
            return new Result(packableBlobs.get(), packedBlobs.get(), chunksWritten.get(), failedReferenceUpdates.get());
        }
    }

    private final BlobStoreDAO store;
    private final BlobIdUpdater.Factory updaterFactory;
    private final GenerationAwareBlobId.Configuration generations;
    private final Clock clock;
    private final CompactionConfiguration configuration;
    private final ChunkPacker packer;

    public InitialCompaction(BlobStoreDAO store, BlobId.Factory blobIdFactory, BlobIdUpdater.Factory updaterFactory,
                             GenerationAwareBlobId.Configuration generations, Clock clock, CompactionConfiguration configuration) {
        this(store, blobIdFactory, updaterFactory, generations, clock, configuration, ChunkPacker.REPLACEMENT_RETRY);
    }

    @VisibleForTesting
    InitialCompaction(BlobStoreDAO store, BlobId.Factory blobIdFactory, BlobIdUpdater.Factory updaterFactory,
                      GenerationAwareBlobId.Configuration generations, Clock clock, CompactionConfiguration configuration,
                      Retry replacementRetry) {
        this.store = store;
        this.updaterFactory = updaterFactory;
        this.generations = generations;
        this.clock = clock;
        this.configuration = configuration;
        this.packer = new ChunkPacker(store, blobIdFactory, replacementRetry);
    }

    public Mono<Result> compact(CompactionTarget target) {
        return compact(target, new Counters());
    }

    Mono<Result> compact(CompactionTarget target, Counters counters) {
        if (target.isActive(generations, clock.instant())) {
            return Mono.error(new IllegalArgumentException(target + " is still an active generation"));
        }
        return Mono.defer(() -> {
            ReferenceSet references = new ReferenceSet(configuration);
            return Mono.usingWhen(
                    updaterFactory.forPredicate(blobId -> target.contains(blobId) && !ChunkMarker.isChunkId(blobId),
                        references.observer(target)),
                    updater -> pack(target, references, updater, counters),
                    BlobIdUpdater::cleanup)
                .then(Mono.fromCallable(counters::result));
        });
    }

    private Mono<Void> pack(CompactionTarget target, ReferenceSet references, BlobIdUpdater updater, Counters counters) {
        Flux<ChunkPacker.Candidate> candidates = Flux.fromIterable(target.prefixes())
            .concatMap(prefix -> store.listBlobs(target.bucketName(), prefix))
            .filter(blobId -> !ChunkMarker.isChunkId(blobId) && references.mightBeReferenced(blobId))
            .flatMap(blobId -> readPackable(target.bucketName(), blobId), configuration.concurrency())
            .doOnNext(any -> counters.packableBlobs.incrementAndGet());

        return ChunkPacker.windows(candidates, ChunkPacker.Candidate::slotSize, configuration.chunkTargetSize())
            .filter(window -> window.size() > 1)
            .concatMap(window -> packer.pack(target.bucketName(), window, updater))
            .doOnNext(counters::record)
            .then();
    }

    /** Reads at most {@code maxPackableSize} bytes: larger blobs are skipped without being read entirely. */
    private Mono<ChunkPacker.Candidate> readPackable(BucketName bucketName, BlobId blobId) {
        long maxPackableSize = configuration.maxPackableSize();
        return store.readRange(bucketName, blobId, 0, Optional.of(maxPackableSize - 1))
            .filter(range -> BlobStoreDAO.totalObjectSize(range) <= maxPackableSize)
            .map(range -> BytesBlob.of(ChunkedBlobStoreDAO.payload(range), range.metadata()))
            // An empty blob has no byte range.
            .onErrorResume(IllegalArgumentException.class, e -> Mono.from(store.readBytes(bucketName, blobId)))
            .map(blob -> new ChunkPacker.Candidate(blobId, blob))
            .filter(candidate -> candidate.slotSize() <= maxPackableSize)
            // Deleted since listed.
            .onErrorResume(ObjectNotFoundException.class, e -> Mono.empty());
    }
}
