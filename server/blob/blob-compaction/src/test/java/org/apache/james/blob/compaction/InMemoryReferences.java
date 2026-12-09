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

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobIdUpdater;

import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableMap;

import reactor.core.publisher.Mono;

/** A metadata store of named rows referencing blobs, following the {@link BlobIdUpdater} contract. */
final class InMemoryReferences implements BlobIdUpdater.Factory {
    private final Map<String, BlobId> rows = new ConcurrentHashMap<>();
    private final AtomicInteger openUpdaters = new AtomicInteger();
    private volatile Predicate<BlobId> failingReplacements = any -> false;

    void reference(String row, BlobId blobId) {
        rows.put(row, blobId);
    }

    void remove(String row) {
        rows.remove(row);
    }

    Map<String, BlobId> rows() {
        return ImmutableMap.copyOf(rows);
    }

    /** Replacing references to these identifiers fails, whatever the number of retries. */
    void failReplacementsOf(Predicate<BlobId> failing) {
        this.failingReplacements = failing;
    }

    int openUpdaters() {
        return openUpdaters.get();
    }

    @Override
    public Mono<BlobIdUpdater> forPredicate(Predicate<BlobId> generationCondition, Consumer<BlobId> referencedBlobIdObserver) {
        return Mono.fromCallable(() -> {
            Map<String, BlobId> indexed = new HashMap<>();
            rows.forEach((row, blobId) -> {
                referencedBlobIdObserver.accept(blobId);
                if (generationCondition.test(blobId)) {
                    indexed.put(row, blobId);
                }
            });
            openUpdaters.incrementAndGet();
            return new Updater(ImmutableMap.copyOf(indexed));
        });
    }

    private class Updater implements BlobIdUpdater {
        private final Map<String, BlobId> snapshot;
        private final AtomicBoolean cleaned = new AtomicBoolean();

        private Updater(Map<String, BlobId> snapshot) {
            this.snapshot = snapshot;
        }

        @Override
        public Mono<Void> replaceReferences(BlobId oldId, BlobId newId) {
            return Mono.fromRunnable(() -> {
                Preconditions.checkState(!cleaned.get(), "Replacement after cleanup");
                if (failingReplacements.test(oldId)) {
                    throw new IllegalStateException("Injected failure replacing " + oldId.asString());
                }
                snapshot.forEach((row, blobId) -> {
                    if (blobId.equals(oldId)) {
                        // Rows deleted or changed since the snapshot are left alone.
                        rows.replace(row, oldId, newId);
                    }
                });
            });
        }

        @Override
        public Mono<Void> cleanup() {
            return Mono.fromRunnable(() -> {
                if (cleaned.compareAndSet(false, true)) {
                    openUpdaters.decrementAndGet();
                }
            });
        }
    }
}
