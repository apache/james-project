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

import java.time.Duration;
import java.util.List;
import java.util.function.ToLongFunction;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobIdUpdater;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BlobStoreDAO.BytesBlob;
import org.apache.james.blob.api.BucketName;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * Writes blobs into new chunks and points their references to the resulting slots. Shared by initial compaction,
 * which packs standalone blobs, and re-compaction, which moves the live slots of existing chunks.
 *
 * <p>A chunk is stored before any reference to it is written, and the packed blobs are left in place, so a failure
 * at any step leaves references that still resolve: at worst an unreferenced chunk, which re-compaction deletes.</p>
 */
final class ChunkPacker {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkPacker.class);
    static final Retry REPLACEMENT_RETRY = Retry.backoff(3, Duration.ofMillis(100));

    /** A blob to pack, and the identifier its references currently use. */
    record Candidate(BlobId reference, BytesBlob blob) {
        long slotSize() {
            return ChunkWriter.encodedSlotSize(blob);
        }
    }

    record Packing(int slots, int failedReplacements) {
    }

    private record Relocation(BlobId from, BlobId to) {
    }

    private record WrittenChunk(BlobId id, byte[] bytes, List<Relocation> relocations) {
    }

    private final BlobStoreDAO store;
    private final BlobId.Factory blobIdFactory;
    private final Retry replacementRetry;

    ChunkPacker(BlobStoreDAO store, BlobId.Factory blobIdFactory, Retry replacementRetry) {
        this.store = store;
        this.blobIdFactory = blobIdFactory;
        this.replacementRetry = replacementRetry;
    }

    /**
     * Groups items into windows whose chunk, header, slots, footer and trailer included, does not exceed the target
     * size. An item larger than the target gets a window of its own.
     */
    static <T> Flux<List<T>> windows(Flux<T> items, ToLongFunction<T> slotSize, long chunkTargetSize) {
        return Flux.defer(() -> {
            ChunkBudget budget = new ChunkBudget(chunkTargetSize);
            return items.bufferUntil(item -> budget.startsNewChunk(slotSize.applyAsLong(item)), true);
        });
    }

    /** Stores the window as one chunk, in the generation of its first reference, then replaces the references. */
    Mono<Packing> pack(BucketName bucketName, List<Candidate> window, BlobIdUpdater updater) {
        return Mono.fromCallable(() -> write(window))
            .flatMap(chunk -> Mono.from(store.save(bucketName, chunk.id(), BytesBlob.of(chunk.bytes())))
                .then(Flux.fromIterable(chunk.relocations())
                    .concatMap(relocation -> replace(updater, relocation))
                    .reduce(0, Integer::sum)))
            .map(failedReplacements -> new Packing(window.size(), failedReplacements));
    }

    private WrittenChunk write(List<Candidate> window) {
        BlobId chunk = ChunkIds.newChunk(window.get(0).reference(), blobIdFactory);
        ChunkWriter writer = new ChunkWriter();
        ImmutableList<Relocation> relocations = window.stream()
            .map(candidate -> new Relocation(candidate.reference(),
                new SlotAddress(chunk, writer.addSlot(candidate.blob())).asBlobId(blobIdFactory)))
            .collect(ImmutableList.toImmutableList());
        return new WrittenChunk(chunk, writer.finish(), relocations);
    }

    /** Retries, then gives up on this reference: it still points to the packed blob, which stays readable. */
    private Mono<Integer> replace(BlobIdUpdater updater, Relocation relocation) {
        return updater.replaceReferences(relocation.from(), relocation.to())
            .retryWhen(replacementRetry)
            .thenReturn(0)
            .onErrorResume(e -> {
                LOGGER.warn("Failed to replace references to {} by {}", relocation.from().asString(), relocation.to().asString(), e);
                return Mono.just(1);
            });
    }

    private static final class ChunkBudget {
        private final long chunkTargetSize;
        private long chunkSize = ChunkFormat.EMPTY_CHUNK_SIZE;

        private ChunkBudget(long chunkTargetSize) {
            this.chunkTargetSize = chunkTargetSize;
        }

        private boolean startsNewChunk(long slotSize) {
            long cost = slotSize + ChunkFormat.FOOTER_ENTRY_SIZE;
            boolean startsNewChunk = chunkSize > ChunkFormat.EMPTY_CHUNK_SIZE && chunkSize + cost > chunkTargetSize;
            chunkSize = (startsNewChunk ? ChunkFormat.EMPTY_CHUNK_SIZE : chunkSize) + cost;
            return startsNewChunk;
        }
    }
}
