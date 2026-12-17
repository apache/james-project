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

import java.util.Arrays;

/**
 * Patched frame of reference (PFOR) encoding of a sorted list of UIDs.
 *
 * <p>UIDs are encoded as the gaps between consecutive UIDs minus one, so that a run of consecutive UIDs encodes as zeros.
 * Gaps are grouped in blocks of {@value #BLOCK_SIZE} and bit-packed at the width chosen for each block. The few gaps
 * exceeding that width are stored apart as exceptions, so that a single large gap does not widen the whole block.</p>
 *
 * <p>Block layout: width (1 byte), exception count (1 byte), the packed gaps (4 * width bytes, little endian), then for
 * each exception its position in the block (1 byte) and the bits above the width (varint).</p>
 *
 * <p>Gaps are computed in 32-bit arithmetic: decoding is exact for any int[] that encoding received.</p>
 *
 * <p>References:</p>
 * <ul>
 *     <li>M. Zukowski, S. Heman, N. Nes, P. Boncz, Super-Scalar RAM-CPU Cache Compression, ICDE 2006, which introduced
 *     PFOR: <a href="https://doi.org/10.1109/ICDE.2006.150">https://doi.org/10.1109/ICDE.2006.150</a></li>
 *     <li>D. Lemire, L. Boytsov, Decoding billions of integers per second through vectorization, which surveys its
 *     variants, among which this one storing the high bits of the exceptions apart:
 *     <a href="https://arxiv.org/abs/1209.2137">https://arxiv.org/abs/1209.2137</a></li>
 * </ul>
 */
final class PforUidCodec {
    static final int BLOCK_SIZE = 128;
    private static final int BYTES_PER_WIDTH_BIT = BLOCK_SIZE / Byte.SIZE;
    private static final int ESTIMATED_BYTES_PER_EXCEPTION = 3;
    private static final int MAX_EXCEPTIONS = 255;

    private PforUidCodec() {
    }

    static byte[] encode(int[] uids, int count) {
        Output output = new Output(count / 2 + 16);
        int[] block = new int[BLOCK_SIZE];
        int[] widthHistogram = new int[Integer.SIZE + 1];
        int previous = 0;
        for (int start = 0; start < count; start += BLOCK_SIZE) {
            int size = Math.min(BLOCK_SIZE, count - start);
            Arrays.fill(widthHistogram, 0);
            for (int i = 0; i < BLOCK_SIZE; i++) {
                int gap = 0;
                if (i < size) {
                    gap = uids[start + i] - previous - 1;
                    previous = uids[start + i];
                }
                block[i] = gap;
                widthHistogram[bitWidth(gap)]++;
            }
            int width = chooseWidth(widthHistogram);
            int exceptions = 0;
            for (int i = 0; i < BLOCK_SIZE; i++) {
                if (bitWidth(block[i]) > width) {
                    exceptions++;
                }
            }
            output.writeByte(width);
            output.writeByte(exceptions);
            pack(block, width, output);
            for (int i = 0; i < BLOCK_SIZE && exceptions > 0; i++) {
                if (bitWidth(block[i]) > width) {
                    output.writeByte(i);
                    output.writeVarint(block[i] >>> width);
                }
            }
        }
        return output.toByteArray();
    }

    static int[] decode(byte[] data, int count, int extraCapacity) {
        int[] uids = new int[roundUpToBlock(count) + extraCapacity];
        int position = 0;
        int previous = 0;
        for (int start = 0; start < count; start += BLOCK_SIZE) {
            int width = data[position++] & 0xFF;
            int exceptions = data[position++] & 0xFF;
            position = unpack(data, position, width, uids, start);
            for (int e = 0; e < exceptions; e++) {
                int index = data[position++] & 0xFF;
                int value = 0;
                int shift = 0;
                int b;
                do {
                    b = data[position++];
                    value |= (b & 0x7F) << shift;
                    shift += 7;
                } while ((b & 0x80) != 0);
                uids[start + index] |= value << width;
            }
            int end = Math.min(start + BLOCK_SIZE, count);
            for (int i = start; i < end; i++) {
                previous += uids[i] + 1;
                uids[i] = previous;
            }
        }
        Arrays.fill(uids, count, uids.length, 0);
        return uids;
    }

    private static int roundUpToBlock(int count) {
        return (count + BLOCK_SIZE - 1) / BLOCK_SIZE * BLOCK_SIZE;
    }

    private static int bitWidth(int value) {
        return Integer.SIZE - Integer.numberOfLeadingZeros(value);
    }

    private static int chooseWidth(int[] widthHistogram) {
        int maxWidth = Integer.SIZE;
        while (maxWidth > 0 && widthHistogram[maxWidth] == 0) {
            maxWidth--;
        }
        int bestWidth = maxWidth;
        long bestCost = Long.MAX_VALUE;
        int exceptions = 0;
        for (int width = maxWidth; width >= 0 && exceptions <= MAX_EXCEPTIONS; width--) {
            long cost = (long) BYTES_PER_WIDTH_BIT * width + (long) ESTIMATED_BYTES_PER_EXCEPTION * exceptions;
            if (cost < bestCost) {
                bestCost = cost;
                bestWidth = width;
            }
            exceptions += widthHistogram[width];
        }
        return bestWidth;
    }

    private static void pack(int[] block, int width, Output output) {
        if (width == 0) {
            return;
        }
        long mask = (1L << width) - 1;
        long accumulator = 0;
        int bits = 0;
        for (int value : block) {
            accumulator |= (value & mask) << bits;
            bits += width;
            if (bits >= Integer.SIZE) {
                output.writeInt((int) accumulator);
                accumulator >>>= Integer.SIZE;
                bits -= Integer.SIZE;
            }
        }
    }

    private static int unpack(byte[] data, int position, int width, int[] uids, int start) {
        if (width == 0) {
            Arrays.fill(uids, start, start + BLOCK_SIZE, 0);
            return position;
        }
        long mask = (1L << width) - 1;
        long accumulator = 0;
        int bits = 0;
        for (int i = 0; i < BLOCK_SIZE; i++) {
            if (bits < width) {
                long word = (data[position] & 0xFFL)
                    | (data[position + 1] & 0xFFL) << 8
                    | (data[position + 2] & 0xFFL) << 16
                    | (data[position + 3] & 0xFFL) << 24;
                position += 4;
                accumulator |= word << bits;
                bits += Integer.SIZE;
            }
            uids[start + i] = (int) (accumulator & mask);
            accumulator >>>= width;
            bits -= width;
        }
        return position;
    }

    private static final class Output {
        private byte[] buffer;
        private int position;

        Output(int initialCapacity) {
            this.buffer = new byte[initialCapacity];
        }

        private void ensureCapacity(int additional) {
            if (position + additional > buffer.length) {
                buffer = Arrays.copyOf(buffer, Math.max(buffer.length * 2, position + additional));
            }
        }

        void writeByte(int value) {
            ensureCapacity(1);
            buffer[position++] = (byte) value;
        }

        void writeInt(int value) {
            ensureCapacity(4);
            buffer[position++] = (byte) value;
            buffer[position++] = (byte) (value >>> 8);
            buffer[position++] = (byte) (value >>> 16);
            buffer[position++] = (byte) (value >>> 24);
        }

        void writeVarint(int value) {
            ensureCapacity(5);
            while ((value & ~0x7F) != 0) {
                buffer[position++] = (byte) ((value & 0x7F) | 0x80);
                value >>>= 7;
            }
            buffer[position++] = (byte) value;
        }

        byte[] toByteArray() {
            return Arrays.copyOf(buffer, position);
        }
    }
}
