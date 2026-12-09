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

import static org.apache.james.blob.compaction.ChunkFormat.EMPTY_CHUNK_SIZE;
import static org.apache.james.blob.compaction.ChunkFormat.HEADER_SIZE;
import static org.apache.james.blob.compaction.ChunkFormat.TRAILER_SIZE;

import java.util.Optional;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BucketName;

import reactor.core.publisher.Mono;

/** Reads the footer of a stored chunk with three ranged reads: header, trailer, then footer. */
final class ChunkFooterReader {
    private ChunkFooterReader() {
    }

    static Mono<ChunkFooter> read(BlobStoreDAO store, BucketName bucketName, BlobId chunk) {
        return store.readRange(bucketName, chunk, 0, Optional.of(HEADER_SIZE - 1L))
            .onErrorMap(IllegalArgumentException.class, e -> new ChunkFormatException("Not a chunk: " + chunk.asString(), e))
            .flatMap(headerRange -> {
                long chunkSize = BlobStoreDAO.totalObjectSize(headerRange);
                ChunkHeader header = ChunkParser.parseHeader(ChunkedBlobStoreDAO.payload(headerRange));
                if (chunkSize < EMPTY_CHUNK_SIZE) {
                    return Mono.error(new ChunkFormatException("Not a chunk: " + chunkSize + " bytes"));
                }
                return readRange(store, bucketName, chunk, chunkSize - TRAILER_SIZE, TRAILER_SIZE)
                    .map(trailer -> ChunkParser.parseTrailer(trailer, chunkSize))
                    .flatMap(trailer -> readRange(store, bucketName, chunk, trailer.footerOffset(), trailer.footerLength())
                        .map(footer -> ChunkParser.parseFooter(footer, trailer, header)));
            });
    }

    private static Mono<byte[]> readRange(BlobStoreDAO store, BucketName bucketName, BlobId chunk, long offset, long length) {
        return store.readRange(bucketName, chunk, offset, Optional.of(offset + length - 1))
            .map(ChunkedBlobStoreDAO::payload);
    }

    /** Size of a chunk with these slots, the slots being contiguous after the header. */
    static long chunkSize(ChunkFooter footer) {
        long slotBytes = footer.slots().stream().mapToLong(SlotLocation::length).sum();
        return EMPTY_CHUNK_SIZE + slotBytes + (long) footer.slots().size() * ChunkFormat.FOOTER_ENTRY_SIZE;
    }
}
