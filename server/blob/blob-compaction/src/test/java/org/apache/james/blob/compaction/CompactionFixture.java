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
import java.util.function.Predicate;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;
import org.reactivestreams.Publisher;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

final class CompactionFixture {
    static final BucketName BUCKET = BucketName.DEFAULT;
    static final BlobId.Factory BLOB_ID_FACTORY = FuzzedBlobIds.GENERATION_AWARE;
    static final GenerationAwareBlobId.Configuration GENERATIONS = GenerationAwareBlobId.Configuration.DEFAULT;
    static final Clock CLOCK = Clock.systemUTC();
    static final CompactionTarget TARGET = new CompactionTarget(BUCKET, 1, 689);

    private CompactionFixture() {
    }

    /** Small chunks, and a Bloom filter without false positives in practice, for exact assertions. */
    static CompactionConfiguration configuration(long chunkTargetSize, long maxPackableSize, double deadRatio, long smallChunkSize) {
        return new CompactionConfiguration(chunkTargetSize, maxPackableSize, deadRatio, smallChunkSize, 100_000, 1e-9, 4);
    }

    static BlobId blobId(String hash) {
        return BLOB_ID_FACTORY.parse("1_689_" + hash);
    }

    static boolean isSlotAddress(BlobId blobId) {
        return SlotAddress.parse(blobId, BLOB_ID_FACTORY).isPresent();
    }

    static long countObjects(BlobStoreDAO store, Predicate<BlobId> filter) {
        return Flux.from(store.listBlobs(BUCKET)).filter(filter).count().block();
    }

    /** Memory storage whose writes can be made to fail. */
    static class FaultyStore extends MemoryBlobStoreDAO {
        private volatile Predicate<BlobId> failingSaves = any -> false;

        void failSavesOf(Predicate<BlobId> failing) {
            this.failingSaves = failing;
        }

        @Override
        public Publisher<Void> save(BucketName bucketName, BlobId blobId, Blob blob) {
            if (failingSaves.test(blobId)) {
                return Mono.error(new IllegalStateException("Injected failure saving " + blobId.asString()));
            }
            return super.save(bucketName, blobId, blob);
        }
    }
}
