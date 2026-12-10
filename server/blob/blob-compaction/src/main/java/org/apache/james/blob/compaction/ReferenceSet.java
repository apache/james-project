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

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

import org.apache.james.blob.api.BlobId;

import com.google.common.hash.BloomFilter;
import com.google.common.hash.Funnel;

/**
 * References into a compacted generation, as observed while preparing a {@link org.apache.james.blob.api.BlobIdUpdater}.
 * Bounded in memory: it may contain identifiers that are not referenced, but never misses one that is.
 *
 * <p>Each set hashes with its own random salt, so that a false positive in one pass is unlikely to repeat in the next
 * one and keep a dead chunk forever.</p>
 */
final class ReferenceSet {
    private final BloomFilter<CharSequence> references;

    ReferenceSet(CompactionConfiguration configuration) {
        long salt = ThreadLocalRandom.current().nextLong();
        Funnel<CharSequence> funnel = (blobId, sink) -> sink.putLong(salt).putString(blobId, StandardCharsets.UTF_8);
        this.references = BloomFilter.create(funnel, configuration.expectedReferences(),
            configuration.referenceFalsePositiveRate());
    }

    /** Non-blocking: Guava Bloom filters are lock-free. */
    Consumer<BlobId> observer(CompactionTarget target) {
        return blobId -> {
            if (target.contains(blobId)) {
                references.put(blobId.asString());
            }
        };
    }

    boolean mightBeReferenced(BlobId blobId) {
        return references.mightContain(blobId.asString());
    }
}
