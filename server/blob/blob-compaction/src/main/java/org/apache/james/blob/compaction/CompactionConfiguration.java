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

import com.google.common.base.Preconditions;

/**
 * Tuning of the compaction algorithms.
 *
 * @param chunkTargetSize maximal size of the chunks written by compaction. Chunks are built in memory.
 * @param maxPackableSize blobs whose encoded slot, metadata included, is larger are left standalone.
 * @param reCompactionDeadRatio re-compaction rewrites a chunk once this fraction of its slot bytes is unreferenced.
 * @param smallChunkSize re-compaction merges chunks smaller than this. Any such chunk and any packable slot fit
 *                       together in one chunk, so that two small chunks always merge.
 * @param expectedReferences expected number of references to the compacted generation. It sizes the Bloom filter
 *                           collecting them: more references only raise its false positive rate.
 * @param referenceFalsePositiveRate false positive rate of that Bloom filter. A false positive packs an unreferenced
 *                                   blob or keeps a dead slot, and never loses data. A chunk is only deleted by a pass
 *                                   where none of its slots is a false positive, so this rate times the number of slots
 *                                   per chunk must stay well below 1. The filter takes about 36 MB for 10 million
 *                                   references at 1e-6, growing with the logarithm of the inverse rate.
 * @param concurrency number of blobs or chunks read concurrently.
 */
public record CompactionConfiguration(long chunkTargetSize, long maxPackableSize, double reCompactionDeadRatio,
                                      long smallChunkSize, long expectedReferences, double referenceFalsePositiveRate,
                                      int concurrency) {
    private static final long MEGABYTE = 1024 * 1024;

    public static final CompactionConfiguration DEFAULT = new CompactionConfiguration(100 * MEGABYTE, MEGABYTE, 0.5,
        50 * MEGABYTE, 10_000_000, 1e-6, 8);

    public CompactionConfiguration {
        Preconditions.checkArgument(chunkTargetSize <= ChunkFormat.MAX_CHUNK_SIZE, "'chunkTargetSize' must not exceed %s", ChunkFormat.MAX_CHUNK_SIZE);
        Preconditions.checkArgument(maxPackableSize >= ChunkFormat.MIN_SLOT_SIZE, "'maxPackableSize' must be at least %s", ChunkFormat.MIN_SLOT_SIZE);
        Preconditions.checkArgument(reCompactionDeadRatio > 0 && reCompactionDeadRatio <= 1, "'reCompactionDeadRatio' must be in ]0, 1]");
        Preconditions.checkArgument(smallChunkSize >= ChunkFormat.EMPTY_CHUNK_SIZE, "'smallChunkSize' must be at least %s", ChunkFormat.EMPTY_CHUNK_SIZE);
        Preconditions.checkArgument(smallChunkSize + maxPackableSize + ChunkFormat.FOOTER_ENTRY_SIZE <= chunkTargetSize,
            "A small chunk and a packable slot must fit in 'chunkTargetSize'");
        Preconditions.checkArgument(expectedReferences > 0, "'expectedReferences' must be strictly positive");
        Preconditions.checkArgument(referenceFalsePositiveRate > 0 && referenceFalsePositiveRate < 1, "'referenceFalsePositiveRate' must be in ]0, 1[");
        Preconditions.checkArgument(concurrency > 0, "'concurrency' must be strictly positive");
    }
}
