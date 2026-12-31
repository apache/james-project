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
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobIdUpdater;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.ChunkMarker;
import org.apache.james.blob.api.ObjectNotFoundException;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * Reclaims the space of unreferenced slots in the chunks of a generation.
 *
 * <p>Each chunk is classified from its footer and the references observed while preparing the {@link BlobIdUpdater}:
 * a chunk without referenced slots is deleted; a chunk whose unreferenced bytes reach
 * {@link CompactionConfiguration#reCompactionDeadRatio()}, or which is smaller than
 * {@link CompactionConfiguration#smallChunkSize()}, has its referenced slots moved to new chunks; other chunks are
 * kept. Moved slots are copied as they are stored.</p>
 *
 * <p>A chunk whose slots were moved is not deleted by the same pass: references created after the updater snapshot
 * may still point to it. The next pass deletes it once it observes no reference to it. Slot addresses are only written
 * by compaction, through the updater, so the updater observes all of them. Readers holding an old address retry
 * through the metadata store.</p>
 *
 * <p>Only inactive generations can be compacted, and passes over the same generation must not run concurrently:
 * a chunk written by a concurrent initial compaction would be deleted before its references are written.</p>
 */
public class ReCompaction {
    private static final Logger LOGGER = LoggerFactory.getLogger(ReCompaction.class);

    public record Result(long inspectedChunks, long deletedChunks, long unreadableChunks, long movedSlots,
                         long chunksWritten, long failedReferenceUpdates) {
    }

    private enum Decision {
        DELETE,
        MOVE_LIVE_SLOTS,
        KEEP
    }

    private record Inspection(BlobId chunk, List<SlotLocation> liveSlots, boolean hasDeadSlots, Decision decision) {
    }

    /** A live slot to move, with the chunk it comes from. */
    private record LiveSlot(ChunkPacker.Candidate candidate, BlobId chunk, boolean chunkHasDeadSlots) {
    }

    static final class Counters {
        private final AtomicLong inspectedChunks = new AtomicLong();
        private final AtomicLong deletedChunks = new AtomicLong();
        private final AtomicLong unreadableChunks = new AtomicLong();
        private final AtomicLong movedSlots = new AtomicLong();
        private final AtomicLong chunksWritten = new AtomicLong();
        private final AtomicLong failedReferenceUpdates = new AtomicLong();

        private void record(ChunkPacker.Packing packing) {
            movedSlots.addAndGet(packing.slots());
            chunksWritten.incrementAndGet();
            failedReferenceUpdates.addAndGet(packing.failedReplacements());
        }

        Result result() {
            return new Result(inspectedChunks.get(), deletedChunks.get(), unreadableChunks.get(), movedSlots.get(),
                chunksWritten.get(), failedReferenceUpdates.get());
        }
    }

    private final BlobStoreDAO store;
    private final BlobId.Factory blobIdFactory;
    private final BlobIdUpdater.Factory updaterFactory;
    private final GenerationAwareBlobId.Configuration generations;
    private final Clock clock;
    private final CompactionConfiguration configuration;
    private final ChunkPacker packer;

    public ReCompaction(BlobStoreDAO store, BlobId.Factory blobIdFactory, BlobIdUpdater.Factory updaterFactory,
                        GenerationAwareBlobId.Configuration generations, Clock clock, CompactionConfiguration configuration) {
        this(store, blobIdFactory, updaterFactory, generations, clock, configuration, ChunkPacker.REPLACEMENT_RETRY);
    }

    @VisibleForTesting
    ReCompaction(BlobStoreDAO store, BlobId.Factory blobIdFactory, BlobIdUpdater.Factory updaterFactory,
                 GenerationAwareBlobId.Configuration generations, Clock clock, CompactionConfiguration configuration,
                 Retry replacementRetry) {
        this.store = store;
        this.blobIdFactory = blobIdFactory;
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
                    updaterFactory.forPredicate(blobId -> target.contains(blobId) && ChunkMarker.isChunkId(blobId),
                        references.observer(target)),
                    updater -> compact(target, references, updater, counters),
                    BlobIdUpdater::cleanup)
                .then(Mono.fromCallable(counters::result));
        });
    }

    private Mono<Void> compact(CompactionTarget target, ReferenceSet references, BlobIdUpdater updater, Counters counters) {
        BucketName bucketName = target.bucketName();
        Flux<LiveSlot> slotsToMove = Flux.fromIterable(target.prefixes())
            .concatMap(prefix -> store.listBlobs(bucketName, prefix))
            .filter(ChunkMarker::isChunkId)
            // Listed before the first write: chunks written by this pass share the listed prefixes, but their slots are
            // not among the observed references, so a listing that sees them would delete them.
            .collectList()
            .flatMapIterable(chunks -> chunks)
            .flatMap(chunk -> inspect(bucketName, chunk, references, counters), configuration.concurrency())
            // One chunk read at a time bounds memory to a chunk and the window being packed.
            .concatMap(inspection -> switch (inspection.decision()) {
                case DELETE -> delete(bucketName, inspection.chunk(), counters);
                case MOVE_LIVE_SLOTS -> liveSlots(bucketName, inspection, counters);
                case KEEP -> Flux.empty();
            });

        return ChunkPacker.windows(slotsToMove, slot -> slot.candidate().slotSize(), configuration.chunkTargetSize())
            .filter(ReCompaction::reclaimsSpace)
            .map(window -> window.stream().map(LiveSlot::candidate).collect(ImmutableList.toImmutableList()))
            .concatMap(window -> packer.pack(bucketName, window, updater))
            .doOnNext(counters::record)
            .then();
    }

    /** Moving slots that all come from one chunk without dead slots would only rewrite that chunk as it is. */
    private static boolean reclaimsSpace(List<LiveSlot> window) {
        return window.stream().anyMatch(LiveSlot::chunkHasDeadSlots)
            || window.stream().map(LiveSlot::chunk).distinct().count() > 1;
    }

    private Mono<Inspection> inspect(BucketName bucketName, BlobId chunk, ReferenceSet references, Counters counters) {
        return ChunkFooterReader.read(store, bucketName, chunk)
            .map(footer -> inspection(chunk, footer, references))
            .doOnNext(any -> counters.inspectedChunks.incrementAndGet())
            .onErrorResume(ObjectNotFoundException.class, e -> Mono.empty())
            .onErrorResume(ChunkFormatException.class, e -> {
                LOGGER.error("Skipping unreadable chunk {}", chunk.asString(), e);
                counters.unreadableChunks.incrementAndGet();
                return Mono.empty();
            });
    }

    private Inspection inspection(BlobId chunk, ChunkFooter footer, ReferenceSet references) {
        ImmutableList<SlotLocation> liveSlots = footer.slots().stream()
            .filter(location -> references.mightBeReferenced(new SlotAddress(chunk, location).asBlobId(blobIdFactory)))
            .collect(ImmutableList.toImmutableList());
        long slotBytes = footer.slots().stream().mapToLong(SlotLocation::length).sum();
        long deadBytes = slotBytes - liveSlots.stream().mapToLong(SlotLocation::length).sum();
        boolean hasDeadSlots = liveSlots.size() < footer.slots().size();
        return new Inspection(chunk, liveSlots, hasDeadSlots, decide(footer, liveSlots, slotBytes, deadBytes));
    }

    private Decision decide(ChunkFooter footer, List<SlotLocation> liveSlots, long slotBytes, long deadBytes) {
        if (liveSlots.isEmpty()) {
            return Decision.DELETE;
        }
        if (deadBytes >= configuration.reCompactionDeadRatio() * slotBytes
            || ChunkFooterReader.chunkSize(footer) < configuration.smallChunkSize()) {
            return Decision.MOVE_LIVE_SLOTS;
        }
        return Decision.KEEP;
    }

    private Flux<LiveSlot> delete(BucketName bucketName, BlobId chunk, Counters counters) {
        return Mono.from(store.delete(bucketName, chunk))
            .then(Mono.fromRunnable(counters.deletedChunks::incrementAndGet))
            .thenMany(Flux.empty());
    }

    /** Reads the whole chunk once, checking its slots against its footer, rather than one ranged read per slot. */
    private Flux<LiveSlot> liveSlots(BucketName bucketName, Inspection inspection, Counters counters) {
        BlobId chunk = inspection.chunk();
        return Mono.from(store.readBytes(bucketName, chunk))
            .flatMapIterable(bytes -> parseLiveSlots(chunk, bytes.payload(), inspection))
            .onErrorResume(ObjectNotFoundException.class, e -> Flux.empty())
            .onErrorResume(ChunkFormatException.class, e -> {
                LOGGER.error("Skipping unreadable chunk {}", chunk.asString(), e);
                counters.unreadableChunks.incrementAndGet();
                return Flux.empty();
            });
    }

    private List<LiveSlot> parseLiveSlots(BlobId chunk, byte[] bytes, Inspection inspection) {
        if (!ChunkParser.parseFooterOf(bytes).slots().containsAll(inspection.liveSlots())) {
            throw new ChunkFormatException("Chunk " + chunk.asString() + " changed since its footer was read");
        }
        return inspection.liveSlots().stream()
            .map(location -> new LiveSlot(
                new ChunkPacker.Candidate(new SlotAddress(chunk, location).asBlobId(blobIdFactory),
                    ChunkParser.parseSlot(ChunkParser.sliceSlot(bytes, location), location)),
                chunk, inspection.hasDeadSlots()))
            .collect(ImmutableList.toImmutableList());
    }
}
