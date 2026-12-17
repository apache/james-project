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

package org.apache.james.imap.processor.base;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Random;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class PforUidCodecTest {
    private static int[] roundTrip(int[] uids) {
        byte[] encoded = PforUidCodec.encode(uids, uids.length);
        return Arrays.copyOf(PforUidCodec.decode(encoded, uids.length, 0), uids.length);
    }

    private static int[] consecutive(int from, int count) {
        return IntStream.rangeClosed(from, from + (count - 1)).toArray();
    }

    static Stream<Arguments> uidLists() {
        Random random = new Random(42);
        return Stream.of(
            Arguments.of("empty", new int[0]),
            Arguments.of("single", new int[] {1}),
            Arguments.of("single large", new int[] {Integer.MAX_VALUE}),
            Arguments.of("one block minus one", consecutive(1, PforUidCodec.BLOCK_SIZE - 1)),
            Arguments.of("one block", consecutive(1, PforUidCodec.BLOCK_SIZE)),
            Arguments.of("one block plus one", consecutive(1, PforUidCodec.BLOCK_SIZE + 1)),
            Arguments.of("consecutive from a large uid", consecutive(Integer.MAX_VALUE - 1000, 1001)),
            Arguments.of("extreme gaps", new int[] {1, 2, Integer.MAX_VALUE - 1, Integer.MAX_VALUE}),
            Arguments.of("a single gap in a block", IntStream.concat(IntStream.rangeClosed(1, 100), IntStream.rangeClosed(1_000_000, 1_000_100)).toArray()),
            Arguments.of("duplicates", new int[] {1, 1, 2, 2, 2, 5, 5}),
            Arguments.of("sparse", random.ints(10_000, 1, Integer.MAX_VALUE).sorted().toArray()),
            Arguments.of("dense with holes", IntStream.rangeClosed(1, 20_000).filter(i -> random.nextInt(100) != 0).toArray()),
            Arguments.of("every gap width", IntStream.range(0, 31).map(i -> 1 << i).toArray()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("uidLists")
    void decodeShouldReturnTheEncodedUids(String name, int[] uids) {
        assertThat(roundTrip(uids)).containsExactly(uids);
    }

    @Test
    void decodeShouldRoundTripRandomLists() {
        Random random = new Random(1234);
        for (int i = 0; i < 2000; i++) {
            int count = random.nextInt(600);
            int maxGap = 1 << random.nextInt(31);
            int[] uids = new int[count];
            long uid = 0;
            for (int j = 0; j < count; j++) {
                uid = Math.min(Integer.MAX_VALUE, uid + 1 + random.nextInt(maxGap) * (random.nextInt(10) == 0 ? 1 : 0));
                uids[j] = (int) uid;
            }
            assertThat(roundTrip(uids)).containsExactly(uids);
        }
    }

    @Test
    void decodeShouldOnlyEncodeTheRequestedCount() {
        int[] uids = {1, 2, 3, 10, 11};

        byte[] encoded = PforUidCodec.encode(uids, 3);

        assertThat(Arrays.copyOf(PforUidCodec.decode(encoded, 3, 0), 3)).containsExactly(1, 2, 3);
    }

    @Test
    void decodeShouldReserveTheExtraCapacityAfterTheUids() {
        int[] uids = consecutive(1, 300);

        int[] decoded = PforUidCodec.decode(PforUidCodec.encode(uids, uids.length), uids.length, 50);

        assertThat(decoded.length).isGreaterThanOrEqualTo(350);
        assertThat(Arrays.copyOfRange(decoded, 300, decoded.length)).containsOnly(0);
    }

    @Test
    void consecutiveUidsShouldEncodeInTwoBytesPerBlock() {
        int[] uids = consecutive(1, 100 * PforUidCodec.BLOCK_SIZE);

        assertThat(PforUidCodec.encode(uids, uids.length)).hasSize(200);
    }

    @Test
    void scatteredHolesShouldCompressWell() {
        Random random = new Random(7);
        int[] uids = IntStream.rangeClosed(1, 100_000).filter(i -> random.nextInt(20) != 0).toArray();

        assertThat(PforUidCodec.encode(uids, uids.length).length)
            .isLessThan(uids.length * Integer.BYTES / 10);
    }
}
