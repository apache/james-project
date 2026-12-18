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

import java.util.SplittableRandom;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;

/**
 * Draws the values a fuzz test consumes from a seeded random generator, so that normal builds can replay generated
 * scenarios instead of committed binary inputs. Only the values the compaction property consumes are supported.
 */
final class SeededDataProvider implements FuzzedDataProvider {
    private final SplittableRandom random;

    SeededDataProvider(long seed) {
        this.random = new SplittableRandom(seed);
    }

    @Override
    public boolean consumeBoolean() {
        return random.nextBoolean();
    }

    @Override
    public int consumeInt(int min, int max) {
        return (int) consumeLong(min, max);
    }

    @Override
    public long consumeLong(long min, long max) {
        if (max == Long.MAX_VALUE) {
            return random.nextLong(min, max);
        }
        return random.nextLong(min, max + 1);
    }

    @Override
    public double consumeProbabilityDouble() {
        return random.nextDouble();
    }

    @Override
    public byte[] consumeBytes(int maxLength) {
        byte[] bytes = new byte[maxLength];
        random.nextBytes(bytes);
        return bytes;
    }

    @Override
    public boolean[] consumeBooleans(int maxLength) {
        throw unsupported();
    }

    @Override
    public byte consumeByte() {
        throw unsupported();
    }

    @Override
    public byte consumeByte(byte min, byte max) {
        throw unsupported();
    }

    @Override
    public byte[] consumeRemainingAsBytes() {
        throw unsupported();
    }

    @Override
    public short consumeShort() {
        throw unsupported();
    }

    @Override
    public short consumeShort(short min, short max) {
        throw unsupported();
    }

    @Override
    public short[] consumeShorts(int maxLength) {
        throw unsupported();
    }

    @Override
    public int consumeInt() {
        throw unsupported();
    }

    @Override
    public int[] consumeInts(int maxLength) {
        throw unsupported();
    }

    @Override
    public long consumeLong() {
        throw unsupported();
    }

    @Override
    public long[] consumeLongs(int maxLength) {
        throw unsupported();
    }

    @Override
    public float consumeFloat() {
        throw unsupported();
    }

    @Override
    public float consumeRegularFloat() {
        throw unsupported();
    }

    @Override
    public float consumeRegularFloat(float min, float max) {
        throw unsupported();
    }

    @Override
    public float consumeProbabilityFloat() {
        throw unsupported();
    }

    @Override
    public double consumeDouble() {
        throw unsupported();
    }

    @Override
    public double consumeRegularDouble() {
        throw unsupported();
    }

    @Override
    public double consumeRegularDouble(double min, double max) {
        throw unsupported();
    }

    @Override
    public char consumeChar() {
        throw unsupported();
    }

    @Override
    public char consumeChar(char min, char max) {
        throw unsupported();
    }

    @Override
    public char consumeCharNoSurrogates() {
        throw unsupported();
    }

    @Override
    public String consumeString(int maxLength) {
        throw unsupported();
    }

    @Override
    public String consumeRemainingAsString() {
        throw unsupported();
    }

    @Override
    public String consumeAsciiString(int maxLength) {
        throw unsupported();
    }

    @Override
    public String consumeRemainingAsAsciiString() {
        throw unsupported();
    }

    @Override
    public int remainingBytes() {
        throw unsupported();
    }

    private static UnsupportedOperationException unsupported() {
        return new UnsupportedOperationException("Not consumed by the compaction property");
    }
}
