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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.stream.IntStream;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO.BytesBlob;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

class ChunkFooterReaderTest {
    private static final BucketName BUCKET = BucketName.DEFAULT;

    private final MemoryBlobStoreDAO store = new MemoryBlobStoreDAO();
    private final BlobId chunk = ChunkIds.newChunk(FuzzedBlobIds.GENERATION_AWARE.parse("1_689_sample"), FuzzedBlobIds.GENERATION_AWARE);

    @Test
    void shouldReadTheFooterOfAChunk() {
        byte[] bytes = chunk(3);

        assertThat(ChunkFooterReader.read(store, BUCKET, chunk).block()).isEqualTo(ChunkParser.parseFooterOf(bytes));
    }

    @Test
    void shouldReadFootersLargerThanATailRead() {
        byte[] bytes = chunk(10_000);

        ChunkFooter footer = ChunkFooterReader.read(store, BUCKET, chunk).block();

        assertThat(footer.slots()).hasSize(10_000);
        assertThat(ChunkFooterReader.chunkSize(footer)).isEqualTo(bytes.length);
    }

    @Test
    void shouldReadTheFooterOfAnEmptyChunk() {
        byte[] bytes = chunk(0);

        ChunkFooter footer = ChunkFooterReader.read(store, BUCKET, chunk).block();

        assertThat(footer.slots()).isEmpty();
        assertThat(ChunkFooterReader.chunkSize(footer)).isEqualTo(bytes.length);
    }

    @Test
    void shouldRejectObjectsThatAreNotChunks() {
        Mono.from(store.save(BUCKET, chunk, BytesBlob.of("not a chunk, but long enough to hold a header and a trailer"))).block();

        assertThatThrownBy(() -> ChunkFooterReader.read(store, BUCKET, chunk).block()).isInstanceOf(ChunkFormatException.class);
    }

    @Test
    void shouldRejectEmptyObjects() {
        Mono.from(store.save(BUCKET, chunk, BytesBlob.of(new byte[0]))).block();

        assertThatThrownBy(() -> ChunkFooterReader.read(store, BUCKET, chunk).block()).isInstanceOf(ChunkFormatException.class);
    }

    @Test
    void shouldRejectTruncatedChunks() {
        byte[] bytes = chunk(3);
        Mono.from(store.save(BUCKET, chunk, BytesBlob.of(Arrays.copyOf(bytes, bytes.length - 1)))).block();

        assertThatThrownBy(() -> ChunkFooterReader.read(store, BUCKET, chunk).block()).isInstanceOf(ChunkFormatException.class);
    }

    private byte[] chunk(int slots) {
        ChunkWriter writer = new ChunkWriter();
        IntStream.range(0, slots).forEach(i -> writer.addSlot(BytesBlob.of("slot " + i)));
        byte[] bytes = writer.finish();
        Mono.from(store.save(BUCKET, chunk, BytesBlob.of(bytes))).block();
        return bytes;
    }
}
