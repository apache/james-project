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

import java.util.List;
import java.util.function.ToLongFunction;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;

class ChunkPackerTest {
    private static final ToLongFunction<Long> SIZE = Long::longValue;
    private static final long ENTRY = ChunkFormat.FOOTER_ENTRY_SIZE;

    @Test
    void windowsShouldFillChunksUpToTheTargetSize() {
        long slot = 100;
        long target = ChunkFormat.EMPTY_CHUNK_SIZE + 3 * (slot + ENTRY);

        assertThat(windows(target, 100L, 100L, 100L, 100L, 100L))
            .containsExactly(List.of(100L, 100L, 100L), List.of(100L, 100L));
    }

    @Test
    void windowsShouldNotExceedTheTargetSize() {
        long target = ChunkFormat.EMPTY_CHUNK_SIZE + 3 * (100 + ENTRY) - 1;

        assertThat(windows(target, 100L, 100L, 100L, 100L))
            .containsExactly(List.of(100L, 100L), List.of(100L, 100L));
    }

    @Test
    void anItemLargerThanTheTargetShouldGetAWindowOfItsOwn() {
        long target = ChunkFormat.EMPTY_CHUNK_SIZE + 2 * (100 + ENTRY);

        assertThat(windows(target, 100L, 1000L, 100L))
            .containsExactly(List.of(100L), List.of(1000L), List.of(100L));
    }

    @Test
    void windowsShouldBeIndependentAcrossSubscriptions() {
        long target = ChunkFormat.EMPTY_CHUNK_SIZE + 2 * (100 + ENTRY);
        Flux<List<Long>> windows = ChunkPacker.windows(Flux.just(100L, 100L, 100L), SIZE, target);

        windows.collectList().block();

        assertThat(windows.collectList().block()).containsExactly(List.of(100L, 100L), List.of(100L));
    }

    private static List<List<Long>> windows(long target, Long... sizes) {
        return ChunkPacker.windows(Flux.just(sizes), SIZE, target).collectList().block();
    }
}
