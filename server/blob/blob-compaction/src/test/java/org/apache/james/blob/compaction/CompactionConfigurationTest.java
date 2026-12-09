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

import java.time.Instant;

import org.apache.james.blob.api.BucketName;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;
import org.junit.jupiter.api.Test;

class CompactionConfigurationTest {
    @Test
    void defaultShouldBeValid() {
        assertThat(CompactionConfiguration.DEFAULT.chunkTargetSize()).isEqualTo(100 * 1024 * 1024);
    }

    @Test
    void aSmallChunkAndAPackableSlotShouldFitInOneChunk() {
        assertThatThrownBy(() -> new CompactionConfiguration(1024, 256, 0.5, 1024 - 256 - ChunkFormat.FOOTER_ENTRY_SIZE + 1, 100, 0.01, 1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(new CompactionConfiguration(1024, 256, 0.5, 1024 - 256 - ChunkFormat.FOOTER_ENTRY_SIZE, 100, 0.01, 1))
            .isNotNull();
    }

    @Test
    void chunksShouldBeAddressableAsByteArrays() {
        assertThatThrownBy(() -> new CompactionConfiguration(ChunkFormat.MAX_CHUNK_SIZE + 1, 256, 0.5, 512, 100, 0.01, 1))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deadRatioShouldBeAFraction() {
        assertThatThrownBy(() -> new CompactionConfiguration(1024, 256, 0, 512, 100, 0.01, 1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompactionConfiguration(1024, 256, 1.1, 512, 100, 0.01, 1))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void falsePositiveRateShouldBeAFraction() {
        assertThatThrownBy(() -> new CompactionConfiguration(1024, 256, 0.5, 512, 100, 0, 1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompactionConfiguration(1024, 256, 0.5, 512, 100, 1, 1))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void targetShouldCoverBothLayouts() {
        CompactionTarget target = new CompactionTarget(BucketName.DEFAULT, 1, 7);

        assertThat(target.contains(FuzzedBlobIds.GENERATION_AWARE.parse("1_7_abc"))).isTrue();
        assertThat(target.contains(FuzzedBlobIds.MINIO.parse("1/7/abc"))).isTrue();
        assertThat(target.contains(FuzzedBlobIds.GENERATION_AWARE.parse("1_70_abc"))).isFalse();
        assertThat(target.contains(FuzzedBlobIds.GENERATION_AWARE.parse("11_7_abc"))).isFalse();
        assertThat(target.contains(FuzzedBlobIds.GENERATION_AWARE.parse("abc"))).isFalse();
    }

    @Test
    void targetShouldRequireAFamily() {
        assertThatThrownBy(() -> new CompactionTarget(BucketName.DEFAULT, GenerationAwareBlobId.NO_FAMILY, 7))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lastTwoGenerationsOfTheConfiguredFamilyShouldBeActive() {
        GenerationAwareBlobId.Configuration configuration = GenerationAwareBlobId.Configuration.DEFAULT;
        Instant now = Instant.ofEpochSecond(10 * configuration.getDuration().toSeconds());

        assertThat(new CompactionTarget(BucketName.DEFAULT, 1, 10).isActive(configuration, now)).isTrue();
        assertThat(new CompactionTarget(BucketName.DEFAULT, 1, 9).isActive(configuration, now)).isTrue();
        assertThat(new CompactionTarget(BucketName.DEFAULT, 1, 8).isActive(configuration, now)).isFalse();
        assertThat(new CompactionTarget(BucketName.DEFAULT, 2, 10).isActive(configuration, now)).isFalse();
    }
}
