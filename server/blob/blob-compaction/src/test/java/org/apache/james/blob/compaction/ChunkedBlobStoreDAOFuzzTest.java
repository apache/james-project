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

import java.util.Optional;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO.BytesBlob;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.DictionaryFile;
import com.code_intelligence.jazzer.junit.FuzzTest;

import reactor.core.publisher.Mono;

/**
 * Whatever the stored chunk and the slot location, a read returns the slot or fails as a format error. Normal builds
 * replay the committed inputs; fuzz with
 * {@code JAZZER_FUZZ=1 mvn -pl server/blob/blob-compaction test -Dtest=ChunkedBlobStoreDAOFuzzTest}.
 */
class ChunkedBlobStoreDAOFuzzTest {
    private static final BucketName BUCKET = BucketName.DEFAULT;
    private static final BlobId SAME_GENERATION = FuzzedBlobIds.GENERATION_AWARE.parse("1_689_sample");

    @FuzzTest(maxDuration = "600s")
    @DictionaryFile(resourcePath = "chunk.dict")
    void slotReadsShouldReturnTheSlotOrFailAsFormatErrors(FuzzedDataProvider data) {
        MemoryBlobStoreDAO storage = new MemoryBlobStoreDAO();
        ChunkedBlobStoreDAO testee = new ChunkedBlobStoreDAO(storage, FuzzedBlobIds.GENERATION_AWARE);
        BlobId chunk = ChunkIds.newChunk(SAME_GENERATION, FuzzedBlobIds.GENERATION_AWARE);

        byte[] bytes;
        Optional<SlotLocation> realSlot = Optional.empty();
        if (data.consumeBoolean()) {
            FuzzedBlobs.WrittenChunk written = FuzzedBlobs.chunk(data);
            bytes = written.bytes();
            if (!written.slots().isEmpty() && data.consumeBoolean()) {
                realSlot = Optional.of(data.pickValue(written.slots()));
            }
        } else {
            bytes = data.consumeBytes(4096);
        }
        Mono.from(storage.save(BUCKET, chunk, BytesBlob.of(bytes))).block();
        SlotLocation location = realSlot.orElseGet(() -> FuzzedBlobIds.location(data));
        BlobId address = new SlotAddress(chunk, location).asBlobId(FuzzedBlobIds.GENERATION_AWARE);

        BytesBlob read;
        try {
            read = Mono.from(testee.readBytes(BUCKET, address)).block();
        } catch (ChunkFormatException e) {
            assertThat(realSlot).isEmpty();
            return;
        }

        byte[] slot = ChunkParser.sliceSlot(bytes, location);
        assertThat(ChunkFormatTest.encodeSlot(read)).isEqualTo(slot);
        realSlot.ifPresent(any -> assertThat(read).isEqualTo(ChunkParser.parseSlot(slot, location)));
    }
}
