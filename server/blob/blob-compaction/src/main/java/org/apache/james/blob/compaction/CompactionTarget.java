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

import java.time.Instant;
import java.util.List;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BucketName;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;

import com.google.common.base.Preconditions;

/** The blobs of one family and generation in a bucket, in the {@code _} and the MinIO {@code /} layouts. */
public record CompactionTarget(BucketName bucketName, int family, long generation) {
    public CompactionTarget {
        Preconditions.checkNotNull(bucketName);
        Preconditions.checkArgument(family > GenerationAwareBlobId.NO_FAMILY, "Blobs without a family have no generation to compact");
        Preconditions.checkArgument(generation >= 0, "'generation' must not be negative");
    }

    List<String> prefixes() {
        return List.of(family + "_" + generation + "_", family + "/" + generation + "/");
    }

    boolean contains(BlobId blobId) {
        String id = blobId.asString();
        return prefixes().stream().anyMatch(id::startsWith);
    }

    /**
     * Same rule as {@link GenerationAwareBlobId#inActiveGeneration}, which protects blobs from the garbage collector:
     * deduplicated saves may still reference the blobs of an active generation.
     */
    public boolean isActive(GenerationAwareBlobId.Configuration configuration, Instant now) {
        long currentGeneration = now.getEpochSecond() / configuration.getDuration().toSeconds();
        return family == configuration.getFamily() && generation >= currentGeneration - 1;
    }
}
