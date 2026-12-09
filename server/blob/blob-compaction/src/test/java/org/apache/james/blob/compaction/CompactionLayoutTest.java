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

import static org.apache.james.blob.compaction.CompactionFixture.BUCKET;
import static org.apache.james.blob.compaction.CompactionFixture.GENERATIONS;
import static org.apache.james.blob.compaction.CompactionFixture.TARGET;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.james.blob.aes.AESBlobStoreDAO;
import org.apache.james.blob.aes.CryptoConfig;
import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BlobStoreDAO.BytesBlob;
import org.apache.james.blob.api.ChunkMarker;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.apache.james.blob.zstd.CompressionConfiguration;
import org.apache.james.blob.zstd.ZstdBlobStoreDAO;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;
import org.apache.james.server.blob.deduplication.MinIOGenerationAwareBlobId;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import reactor.core.publisher.Mono;

/**
 * Compacts 200 mails stored through compression and encryption, in both identifier layouts, and reads them back
 * through the same decorators.
 */
class CompactionLayoutTest {
    private static final int MAIL_COUNT = 200;
    private static final CryptoConfig CRYPTO_CONFIG = CryptoConfig.builder()
        .salt("c603a7327ee3dcbc031d8d34b1096c605feca5e1")
        .password("testing".toCharArray())
        .build();
    private static final CompressionConfiguration ALWAYS_COMPRESS = CompressionConfiguration.builder().enabled(true).threshold(1).build();
    private static final CompactionConfiguration CONFIGURATION = new CompactionConfiguration(8 * 1024, 2 * 1024, 0.5, 4 * 1024, 10_000, 1e-9, 4);

    // Saves happen in generation 689 of the default family.
    private static final Clock SAVE_CLOCK = Clock.fixed(Instant.ofEpochSecond(689 * GENERATIONS.getDuration().toSeconds()), ZoneOffset.UTC);

    static Stream<BlobId.Factory> layouts() {
        return Stream.of(
            new GenerationAwareBlobId.Factory(SAVE_CLOCK, FuzzedBlobIds.PLAIN, GENERATIONS),
            new MinIOGenerationAwareBlobId.Factory(SAVE_CLOCK, GENERATIONS, FuzzedBlobIds.PLAIN));
    }

    @ParameterizedTest
    @MethodSource("layouts")
    void compactedMailsShouldReadBackThroughEveryDecorator(BlobId.Factory blobIdFactory) {
        MemoryBlobStoreDAO storage = new MemoryBlobStoreDAO();
        BlobStoreDAO decorated = new ZstdBlobStoreDAO(new AESBlobStoreDAO(new ChunkedBlobStoreDAO(storage, blobIdFactory), CRYPTO_CONFIG),
            ALWAYS_COMPRESS, new RecordingMetricFactory());
        InMemoryReferences references = new InMemoryReferences();
        List<BlobId> mails = IntStream.range(0, MAIL_COUNT)
            .mapToObj(i -> {
                BlobId blobId = blobIdFactory.of("mail" + i);
                Mono.from(decorated.save(BUCKET, blobId, BytesBlob.of(mail(i)))).block();
                references.reference("mail" + i, blobId);
                return blobId;
            })
            .toList();
        assertThat(mails).allMatch(TARGET::contains);

        InitialCompaction.Result initial = new InitialCompaction(storage, blobIdFactory, references, GENERATIONS, Clock.systemUTC(), CONFIGURATION)
            .compact(TARGET).block();
        IntStream.range(0, MAIL_COUNT).filter(i -> i % 3 != 0).forEach(i -> references.remove("mail" + i));
        mails.forEach(blobId -> Mono.from(storage.delete(BUCKET, blobId)).block());
        ReCompaction reCompaction = new ReCompaction(storage, blobIdFactory, references, GENERATIONS, Clock.systemUTC(), CONFIGURATION);
        reCompaction.compact(TARGET).block();
        reCompaction.compact(TARGET).block();

        assertThat(initial.packedBlobs()).isEqualTo(MAIL_COUNT);
        assertThat(initial.chunksWritten()).isGreaterThan(1);
        references.rows().forEach((row, blobId) -> {
            assertThat(ChunkMarker.isChunkId(blobId)).isTrue();
            int i = Integer.parseInt(row.substring("mail".length()));
            assertThat(Mono.from(decorated.readBytes(BUCKET, blobId)).block().payload()).isEqualTo(mail(i));
        });
        assertThat(references.rows()).hasSize((MAIL_COUNT + 2) / 3);
    }

    private static byte[] mail(int i) {
        return ("""
            From: sender%d@example.com
            To: recipient@example.com
            Subject: Mail %d

            """.formatted(i, i) + "Body line of mail " + i + "\n".repeat(1 + i % 7) + "content ".repeat(i % 50 * 3))
            .getBytes(StandardCharsets.UTF_8);
    }
}
