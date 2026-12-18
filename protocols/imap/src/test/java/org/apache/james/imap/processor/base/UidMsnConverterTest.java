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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.NullableMessageSequenceNumber;
import org.apache.james.util.concurrency.ConcurrentTestRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

class UidMsnConverterTest {
    private static final long INTEGER_MAX_VALUE = Integer.MAX_VALUE;
    private static final int MIN_MESSAGES = 5000;
    private static final int TAIL_SIZE = 1000;

    private UidMsnConverter testee;
    private MessageUid messageUid1;
    private MessageUid messageUid2;
    private MessageUid messageUid3;
    private MessageUid messageUid4;

    @BeforeEach
    void setUp() {
        testee = new UidMsnConverter();
        messageUid1 = MessageUid.of(1);
        messageUid2 = MessageUid.of(2);
        messageUid3 = MessageUid.of(3);
        messageUid4 = MessageUid.of(4);
    }

    @Test
    void getUidShouldReturnEmptyIfNoMessageWithTheGivenMessageNumber() {
        assertThat(testee.getUid(1))
            .isEmpty();
    }

    @Test
    void getUidShouldReturnEmptyIfZero() {
        assertThat(testee.getUid(0))
            .isEmpty();
    }

    @Test
    void loopingGetMSNShouldSucceedForAMillionItems() {
        int count = 1000;
        testee.addAll(IntStream.range(0, count)
            .mapToObj(i -> MessageUid.of(i + 1))
            .collect(Collectors.toList()));

        IntStream.range(0, 1000000)
            .forEach(i -> testee.getMsn(MessageUid.of(i + 1)));
    }

    @Test
    void getUidShouldTheCorrespondingUidIfItExist() {
        testee.addUid(messageUid1);

        assertThat(testee.getUid(1))
            .contains(messageUid1);
    }

    @Test
    void getFirstUidShouldReturnEmptyIfNoMessage() {
        assertThat(testee.getFirstUid()).isEmpty();
    }

    @Test
    void getLastUidShouldReturnEmptyIfNoMessage() {
        assertThat(testee.getLastUid()).isEmpty();
    }

    @Test
    void getFirstUidShouldReturnFirstUidIfAtLeastOneMessage() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);

        assertThat(testee.getFirstUid()).contains(messageUid1);
    }

    @Test
    void getLastUidShouldReturnLastUidIfAtLeastOneMessage() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);

        assertThat(testee.getLastUid()).contains(messageUid2);
    }

    @Test
    void getMsnShouldReturnAbsentIfNoCorrespondingMessage() {
        testee.addUid(messageUid1);

        assertThat(testee.getMsn(messageUid2)).isEqualTo(NullableMessageSequenceNumber.noMessage());
    }

    @Test
    void getMsnShouldReturnMessageNumberIfUidIsThere() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);

        assertThat(testee.getMsn(messageUid2))
            .isEqualTo(NullableMessageSequenceNumber.of(2));
    }

    @Test
    void getNumMessageShouldReturnZeroIfNoMapping() {
        assertThat(testee.getNumMessage())
            .isEqualTo(0);
    }

    @Test
    void getNumMessageShouldReturnTheNumOfMessage() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);

        assertThat(testee.getNumMessage())
            .isEqualTo(2);
    }

    @Test
    void isEmptyShouldReturnTrueIfNoMapping() {
        assertThat(testee.isEmpty())
            .isTrue();
    }

    @Test
    void isEmptyShouldReturnFalseIfMapping() {
        testee.addUid(messageUid1);

        assertThat(testee.isEmpty())
            .isFalse();
    }

    @Test
    void clearShouldClearMapping() {
        testee.addUid(messageUid1);

        testee.clear();

        assertThat(testee.isEmpty())
            .isTrue();
    }

    @Test
    void addUidShouldKeepMessageNumberContiguous() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);
        testee.addUid(messageUid3);
        testee.addUid(messageUid4);
        testee.addUid(messageUid2);

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4));
    }

    @Test
    void addUidShouldNotOverridePreviousMapping() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);
        testee.addUid(messageUid3);
        testee.addUid(messageUid2);

        assertThat(testee.getMsn(messageUid2))
            .isEqualTo(NullableMessageSequenceNumber.of(2));
    }

    @Test
    void removeShouldKeepAMonoticMSNToUIDConversionMappingWhenDeletingBeginning() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);
        testee.addUid(messageUid3);
        testee.addUid(messageUid4);

        testee.remove(messageUid1);

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(
                1, messageUid2,
                2, messageUid3,
                3, messageUid4));
    }

    @Test
    void removeShouldKeepAMonoticMSNToUIDConversionMappingWhenDeletingEnd() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);
        testee.addUid(messageUid3);
        testee.addUid(messageUid4);

        testee.remove(messageUid4);

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3));
    }

    @Test
    void removeShouldKeepAMonoticMSNToUIDConversionMappingWhenDeletingMiddle() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);
        testee.addUid(messageUid3);
        testee.addUid(messageUid4);

        testee.remove(messageUid3);

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid4));
    }

    @Test
    void addUidShouldSupportOutOfOrderUpdates() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid3);
        testee.addUid(messageUid2);
        testee.addUid(messageUid4);

        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4).entrySet());
    }

    @Test
    void addUidShouldLeadToMonoticMSNToUIDConversionWhenInsertInFirstPosition() {
        testee.addUid(messageUid2);
        testee.addUid(messageUid3);
        testee.addUid(messageUid4);
        testee.addUid(messageUid1);

        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4).entrySet());
    }

    @Test
    void addAllShouldLeadToMonoticMSNToUIDConversion() {
        testee.addAll(ImmutableList.of(
            messageUid1,
            messageUid2,
            messageUid3,
            messageUid4));

        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4).entrySet());
    }

    @Test
    void addAllShouldRemoveDuplicates() {
        testee.addUid(messageUid2);
        testee.addAll(ImmutableList.of(
            messageUid1,
            messageUid2,
            messageUid3,
            messageUid4));

        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4).entrySet());
    }

    @Test
    void addAllShouldDeduplicateElements() {
        testee.addUid(messageUid1);

        testee.addAll(ImmutableList.of(
            messageUid1,
            messageUid2,
            messageUid3,
            messageUid4));

        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4).entrySet());
    }

    @Test
    void addAllShouldMergeWithPreviousData() {
        testee.addUid(messageUid1);

        testee.addAll(ImmutableList.of(messageUid2,
            messageUid3,
            messageUid4));

        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4).entrySet());
    }

    @Test
    void addAllShouldMergeAndDeduplicatePreviousData() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid3);

        testee.addAll(ImmutableList.of(messageUid2,
            messageUid3,
            messageUid4));

        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4).entrySet());
    }

    @Test
    void addAllOfUidsAfterTheLastOneShouldSortAndDeduplicateThem() {
        testee.addUid(messageUid1);

        testee.addAll(ImmutableList.of(messageUid4,
            messageUid2,
            messageUid4,
            messageUid3));

        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4).entrySet());
    }

    @Test
    void addAllOfUidsAfterTheLastOneShouldSupportIntOverflow() {
        testee.addUid(MessageUid.of(17));

        testee.addAll(ImmutableList.of(MessageUid.of(Integer.MAX_VALUE + 2L),
            MessageUid.of(36),
            MessageUid.of(Integer.MAX_VALUE + 1L)));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(17),
                2, MessageUid.of(36),
                3, MessageUid.of(Integer.MAX_VALUE + 1L),
                4, MessageUid.of(Integer.MAX_VALUE + 2L)));
    }

    @Test
    void addAllOfAnEmptyCollectionShouldNotChangeTheMapping() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);

        testee.addAll(ImmutableList.of());

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, messageUid1, 2, messageUid2));
    }

    @Test
    void addAllWithOutOfOrderIteratorShouldLeadToMonoticMSNToUIDConversion() {
        testee.addAll(ImmutableList.of(
            messageUid2,
            messageUid3,
            messageUid4,
            messageUid1));

        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(ImmutableMap.of(
                1, messageUid1,
                2, messageUid2,
                3, messageUid3,
                4, messageUid4).entrySet());
    }

    @Test
    void addUidShouldBeIdempotent() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid1);

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, messageUid1));
    }

    @Test
    void removeShouldBeIdempotent() {
        testee.addUid(messageUid1);
        testee.addUid(messageUid2);
        testee.addUid(messageUid3);

        testee.remove(messageUid2);
        testee.remove(messageUid2);

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, messageUid1,
                2, messageUid3));
    }

    @Test
    void addUidShouldSupportIntOverflow() {
        testee.addUid(MessageUid.of(36));
        testee.addUid(MessageUid.of(17));
        testee.addUid(MessageUid.of(Integer.MAX_VALUE + 1L));
        testee.addUid(MessageUid.of(Integer.MAX_VALUE + 2L));
        testee.addUid(MessageUid.of(13));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(13),
                2, MessageUid.of(17),
                3, MessageUid.of(36),
                4, MessageUid.of(Integer.MAX_VALUE + 1L),
                5, MessageUid.of(Integer.MAX_VALUE + 2L)));
    }

    @Test
    void addAllShouldSupportIntOverflow() {
        testee.addAll(ImmutableList.of(MessageUid.of(36),
            MessageUid.of(17),
            MessageUid.of(Integer.MAX_VALUE + 1L),
            MessageUid.of(Integer.MAX_VALUE + 2L),
            MessageUid.of(13)));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(13),
                2, MessageUid.of(17),
                3, MessageUid.of(36),
                4, MessageUid.of(Integer.MAX_VALUE + 1L),
                5, MessageUid.of(Integer.MAX_VALUE + 2L)));
    }

    @Test
    void addAllShouldSupportIntOverflowWhenNonEmpty() {
        testee.addUid(MessageUid.of(17));
        testee.addAll(ImmutableList.of(MessageUid.of(36),
            MessageUid.of(Integer.MAX_VALUE + 1L),
            MessageUid.of(Integer.MAX_VALUE + 2L),
            MessageUid.of(13)));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(13),
                2, MessageUid.of(17),
                3, MessageUid.of(36),
                4, MessageUid.of(Integer.MAX_VALUE + 1L),
                5, MessageUid.of(Integer.MAX_VALUE + 2L)));
    }

    @Test
    void addUidShouldNotCreateDuplicatesInLongMode() {
        testee.addUid(MessageUid.of(17));
        testee.addAll(ImmutableList.of(MessageUid.of(36),
            MessageUid.of(Integer.MAX_VALUE + 1L),
            MessageUid.of(Integer.MAX_VALUE + 2L),
            MessageUid.of(13)));
        testee.addUid(MessageUid.of(13));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(13),
                2, MessageUid.of(17),
                3, MessageUid.of(36),
                4, MessageUid.of(Integer.MAX_VALUE + 1L),
                5, MessageUid.of(Integer.MAX_VALUE + 2L)));
    }

    @Test
    void removeLongShouldNotAlterIntStructure() {
        testee.addUid(MessageUid.of(17));

        testee.remove(MessageUid.of(Integer.MAX_VALUE + 1L));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(17)));
    }

    @Test
    void getMsnShouldReturnNoneWhenUsedForALongAgainstAnIntStructure() {
        testee.addUid(MessageUid.of(17));

        assertThat(testee.getMsn(MessageUid.of(Integer.MAX_VALUE + 1L)))
            .isEqualTo(NullableMessageSequenceNumber.noMessage());
    }

    @Test
    void getMsnShouldWorkForLongStructure() {
        testee.addUid(MessageUid.of(17));
        testee.addUid(MessageUid.of(Integer.MAX_VALUE + 1L));

        assertThat(testee.getMsn(MessageUid.of(Integer.MAX_VALUE + 1L)))
            .isEqualTo(NullableMessageSequenceNumber.of(2));
    }

    @Test
    void getMsnShouldHandleNotFoundForLongStructure() {
        testee.addUid(MessageUid.of(17));
        testee.addUid(MessageUid.of(Integer.MAX_VALUE + 1L));

        assertThat(testee.getMsn(MessageUid.of(Integer.MAX_VALUE + 2L)))
            .isEqualTo(NullableMessageSequenceNumber.noMessage());
    }

    @Test
    void removeShouldWorkForLong() {
        testee.addUid(MessageUid.of(17));
        testee.addUid(MessageUid.of(Integer.MAX_VALUE + 1L));

        testee.remove(MessageUid.of(Integer.MAX_VALUE + 1L));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(17)));
    }

    @Test
    void removeShouldHandleNotFoundForLong() {
        testee.addUid(MessageUid.of(17));
        testee.addUid(MessageUid.of(Integer.MAX_VALUE + 1L));

        testee.remove(MessageUid.of(Integer.MAX_VALUE + 2L));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(17),
                2, MessageUid.of(Integer.MAX_VALUE + 1L)));
    }

    @Test
    void getAndRemoveShouldWorkForLong() {
        testee.addUid(MessageUid.of(17));
        testee.addUid(MessageUid.of(Integer.MAX_VALUE + 1L));

        testee.getAndRemove(MessageUid.of(Integer.MAX_VALUE + 1L));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(17)));
    }

    @Test
    void getAndRemoveShouldHandleNotFoundForLong() {
        testee.addUid(MessageUid.of(17));
        testee.addUid(MessageUid.of(Integer.MAX_VALUE + 1L));

        testee.getAndRemove(MessageUid.of(Integer.MAX_VALUE + 2L));

        assertThat(mapTesteeInternalDataToMsnByUid())
            .isEqualTo(ImmutableMap.of(1, MessageUid.of(17),
                2, MessageUid.of(Integer.MAX_VALUE + 1L)));
    }

    @Test
    void addAndRemoveShouldLeadToMonoticMSNToUIDConversionWhenMixed() throws Exception {
        int initialCount = 1000;
        for (int i = 1; i <= initialCount; i++) {
            testee.addUid(MessageUid.of(i));
        }

        ConcurrentTestRunner.builder()
            .operation((threadNumber, step) -> {
                if (threadNumber == 0) {
                    testee.remove(MessageUid.of(step + 1));
                } else {
                    testee.addUid(MessageUid.of(initialCount + step + 1));
                }
            })
            .threadCount(2)
            .operationCount(initialCount)
            .runSuccessfullyWithin(Duration.ofSeconds(10));

        ImmutableMap.Builder<Integer, MessageUid> resultBuilder = ImmutableMap.builder();
        for (int i = 1; i <= initialCount; i++) {
            resultBuilder.put(i, MessageUid.of(initialCount + i));
        }
        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(resultBuilder.build().entrySet());
    }

    @Test
    void addShouldLeadToMonoticMSNToUIDConversionWhenConcurrent() throws Exception {
        int operationCount = 1000;
        int threadCount = 2;

        ConcurrentTestRunner.builder()
            .operation((threadNumber, step) -> testee.addUid(MessageUid.of((threadNumber * operationCount) + (step + 1))))
            .threadCount(threadCount)
            .operationCount(operationCount)
            .runSuccessfullyWithin(Duration.ofSeconds(10));

        ImmutableMap.Builder<Integer, MessageUid> resultBuilder = ImmutableMap.builder();
        for (int i = 1; i <= threadCount * operationCount; i++) {
            resultBuilder.put(i, MessageUid.of(i));
        }
        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(resultBuilder.build().entrySet());
    }

    @Test
    void removeShouldLeadToMonoticMSNToUIDConversionWhenConcurrent() throws Exception {
        int operationCount = 1000;
        int threadCount = 2;
        for (int i = 1; i <= operationCount * (threadCount + 1); i++) {
            testee.addUid(MessageUid.of(i));
        }

        ConcurrentTestRunner.builder()
            .operation((threadNumber, step) -> testee.remove(MessageUid.of((threadNumber * operationCount) + (step + 1))))
            .threadCount(threadCount)
            .operationCount(operationCount)
            .runSuccessfullyWithin(Duration.ofSeconds(10));

        ImmutableMap.Builder<Integer, MessageUid> resultBuilder = ImmutableMap.builder();
        for (int i = 1; i <= operationCount; i++) {
            resultBuilder.put(i, MessageUid.of((threadCount * operationCount) + i));
        }
        assertThat(mapTesteeInternalDataToMsnByUid().entrySet())
            .containsExactlyElementsOf(resultBuilder.build().entrySet());
    }

    @Nested
    class Compression {
        private static final int COUNT = MIN_MESSAGES * 2;
        private static final int TAIL_FIRST_MSN = COUNT - TAIL_SIZE + 1;

        // UIDs 2, 4, 6...: the MSN of UID n is n / 2
        @BeforeEach
        void setUp() {
            testee.addAll(IntStream.rangeClosed(1, COUNT)
                .mapToObj(i -> MessageUid.of(2L * i))
                .collect(ImmutableList.toImmutableList()));
        }

        private MessageUid uidOfMsn(int msn) {
            return MessageUid.of(2L * msn);
        }

        @Test
        void compressShouldCompressLargeMappings() {
            assertThat(testee.compress(MIN_MESSAGES, TAIL_SIZE)).isTrue();
            assertThat(testee.isCompressed()).isTrue();
            assertThat(testee.uidsAsInts.size()).isEqualTo(TAIL_SIZE);
        }

        @Test
        void compressShouldNotCompressSmallMappings() {
            UidMsnConverter small = new UidMsnConverter();
            small.addAll(IntStream.range(1, MIN_MESSAGES)
                .mapToObj(MessageUid::of)
                .collect(ImmutableList.toImmutableList()));

            assertThat(small.compress(MIN_MESSAGES, TAIL_SIZE)).isFalse();
            assertThat(small.isCompressed()).isFalse();
        }

        @Test
        void compressShouldNotCompressLongMappings() {
            testee.addUid(MessageUid.of(INTEGER_MAX_VALUE + 1));

            assertThat(testee.compress(MIN_MESSAGES, TAIL_SIZE)).isFalse();
        }

        @Test
        void compressShouldBeIdempotent() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            assertThat(testee.compress(MIN_MESSAGES, TAIL_SIZE)).isFalse();
            assertThat(testee.getNumMessage()).isEqualTo(COUNT);
        }

        @Test
        void compressedMappingShouldAnswerLikeTheUncompressedOne() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            assertThat(testee.getNumMessage()).isEqualTo(COUNT);
            assertThat(testee.getFirstUid()).contains(uidOfMsn(1));
            assertThat(testee.getLastUid()).contains(uidOfMsn(COUNT));
            assertThat(testee.allUids()).containsExactlyElementsOf(IntStream.rangeClosed(1, COUNT)
                .mapToObj(this::uidOfMsn)
                .collect(ImmutableList.toImmutableList()));
            assertThat(testee.isEmpty()).isFalse();
            for (int msn = 1; msn <= COUNT; msn++) {
                assertThat(testee.getUid(msn)).contains(uidOfMsn(msn));
                assertThat(testee.getMsn(uidOfMsn(msn))).isEqualTo(NullableMessageSequenceNumber.of(msn));
            }
        }

        @Test
        void operationsOnTheTailShouldNotDecompress() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            assertThat(testee.getNumMessage()).isEqualTo(COUNT);
            assertThat(testee.getFirstUid()).contains(uidOfMsn(1));
            assertThat(testee.getLastUid()).contains(uidOfMsn(COUNT));
            assertThat(testee.allUids()).hasSize(COUNT);
            assertThat(testee.getUid(TAIL_FIRST_MSN)).contains(uidOfMsn(TAIL_FIRST_MSN));
            assertThat(testee.getMsn(uidOfMsn(COUNT))).isEqualTo(NullableMessageSequenceNumber.of(COUNT));
            assertThat(testee.getMsn(MessageUid.of(2L * COUNT - 1))).isEqualTo(NullableMessageSequenceNumber.noMessage());
            assertThat(testee.getUid(COUNT + 1)).isEmpty();
            testee.addUid(MessageUid.of(2L * COUNT + 2));
            testee.addAll(ImmutableList.of(MessageUid.of(2L * COUNT + 10), MessageUid.of(2L * COUNT + 6)));
            assertThat(testee.getAndRemove(uidOfMsn(TAIL_FIRST_MSN))).isEqualTo(NullableMessageSequenceNumber.of(TAIL_FIRST_MSN));
            testee.remove(MessageUid.of(2L * COUNT + 2));

            assertThat(testee.isCompressed()).isTrue();
            assertThat(testee.getNumMessage()).isEqualTo(COUNT + 1);
            assertThat(testee.getLastUid()).contains(MessageUid.of(2L * COUNT + 10));
            assertThat(testee.getMsn(MessageUid.of(2L * COUNT + 6))).isEqualTo(NullableMessageSequenceNumber.of(COUNT));
            assertThat(testee.getUid(TAIL_FIRST_MSN)).contains(uidOfMsn(TAIL_FIRST_MSN + 1));
        }

        @Test
        void removingTheWholeTailShouldKeepTheLastUid() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            for (int msn = TAIL_FIRST_MSN; msn <= COUNT; msn++) {
                testee.remove(uidOfMsn(msn));
            }

            assertThat(testee.isCompressed()).isTrue();
            assertThat(testee.getLastUid()).contains(uidOfMsn(TAIL_FIRST_MSN - 1));
            assertThat(testee.getNumMessage()).isEqualTo(TAIL_FIRST_MSN - 1);
            assertThat(testee.isEmpty()).isFalse();
        }

        @Test
        void addingAfterTheWholeTailWasRemovedShouldAppend() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);
            for (int msn = TAIL_FIRST_MSN; msn <= COUNT; msn++) {
                testee.remove(uidOfMsn(msn));
            }

            testee.addUid(MessageUid.of(2L * COUNT + 2));

            assertThat(testee.isCompressed()).isTrue();
            assertThat(testee.getMsn(MessageUid.of(2L * COUNT + 2))).isEqualTo(NullableMessageSequenceNumber.of(TAIL_FIRST_MSN));
        }

        @Test
        void addAllOfDeliveredMailsShouldAppendWithoutDecompressing() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            testee.addAll(ImmutableList.of(MessageUid.of(2L * COUNT + 4), MessageUid.of(2L * COUNT + 2)));

            assertThat(testee.isCompressed()).isTrue();
            assertThat(testee.getNumMessage()).isEqualTo(COUNT + 2);
            assertThat(testee.getMsn(MessageUid.of(2L * COUNT + 2))).isEqualTo(NullableMessageSequenceNumber.of(COUNT + 1));
            assertThat(testee.getMsn(MessageUid.of(2L * COUNT + 4))).isEqualTo(NullableMessageSequenceNumber.of(COUNT + 2));
        }

        @Test
        void addAllAfterTheWholeTailWasRemovedShouldAppendWithoutDecompressing() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);
            for (int msn = TAIL_FIRST_MSN; msn <= COUNT; msn++) {
                testee.remove(uidOfMsn(msn));
            }

            testee.addAll(ImmutableList.of(MessageUid.of(2L * COUNT + 2)));

            assertThat(testee.isCompressed()).isTrue();
            assertThat(testee.getMsn(MessageUid.of(2L * COUNT + 2))).isEqualTo(NullableMessageSequenceNumber.of(TAIL_FIRST_MSN));
        }

        @Test
        void getMsnOfAnOldMessageShouldDecompress() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            assertThat(testee.getMsn(uidOfMsn(10))).isEqualTo(NullableMessageSequenceNumber.of(10));
            assertThat(testee.isCompressed()).isFalse();
        }

        @Test
        void getMsnOfAMissingOldUidShouldDecompress() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            assertThat(testee.getMsn(MessageUid.of(21))).isEqualTo(NullableMessageSequenceNumber.noMessage());
            assertThat(testee.isCompressed()).isFalse();
        }

        @Test
        void getUidOfAnOldMessageShouldDecompress() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            assertThat(testee.getUid(10)).contains(uidOfMsn(10));
            assertThat(testee.isCompressed()).isFalse();
        }

        @Test
        void removingAnOldMessageShouldDecompressAndShiftTheTail() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            assertThat(testee.getAndRemove(uidOfMsn(10))).isEqualTo(NullableMessageSequenceNumber.of(10));

            assertThat(testee.isCompressed()).isFalse();
            assertThat(testee.getNumMessage()).isEqualTo(COUNT - 1);
            assertThat(testee.getMsn(uidOfMsn(COUNT))).isEqualTo(NullableMessageSequenceNumber.of(COUNT - 1));
        }

        @Test
        void addingAnOldUidShouldDecompressAndInsertIt() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            testee.addUid(MessageUid.of(21));

            assertThat(testee.isCompressed()).isFalse();
            assertThat(testee.getMsn(MessageUid.of(21))).isEqualTo(NullableMessageSequenceNumber.of(11));
            assertThat(testee.getNumMessage()).isEqualTo(COUNT + 1);
        }

        @Test
        void addingAllWithAnOldUidShouldDecompressAndInsertThem() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            testee.addAll(ImmutableList.of(MessageUid.of(2L * COUNT + 2), MessageUid.of(21)));

            assertThat(testee.isCompressed()).isFalse();
            assertThat(testee.getMsn(MessageUid.of(21))).isEqualTo(NullableMessageSequenceNumber.of(11));
            assertThat(testee.getLastUid()).contains(MessageUid.of(2L * COUNT + 2));
            assertThat(testee.getNumMessage()).isEqualTo(COUNT + 2);
        }

        @Test
        void addingAnExistingOldUidShouldNotDuplicateIt() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            testee.addUid(uidOfMsn(10));

            assertThat(testee.getNumMessage()).isEqualTo(COUNT);
        }

        @Test
        void addingAUidAboveIntegersShouldDecompressAndSwitchToLongs() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            testee.addUid(MessageUid.of(INTEGER_MAX_VALUE + 1));

            assertThat(testee.isCompressed()).isFalse();
            assertThat(testee.usesInts).isFalse();
            assertThat(testee.getMsn(uidOfMsn(10))).isEqualTo(NullableMessageSequenceNumber.of(10));
            assertThat(testee.getMsn(MessageUid.of(INTEGER_MAX_VALUE + 1))).isEqualTo(NullableMessageSequenceNumber.of(COUNT + 1));
        }

        @Test
        void addingAllWithAUidAboveIntegersShouldDecompressAndSwitchToLongs() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            testee.addAll(ImmutableList.of(MessageUid.of(INTEGER_MAX_VALUE + 1)));

            assertThat(testee.isCompressed()).isFalse();
            assertThat(testee.usesInts).isFalse();
            assertThat(testee.allUids()).hasSize(COUNT + 1);
            assertThat(testee.getUid(1)).contains(uidOfMsn(1));
        }

        @Test
        void clearShouldDropTheCompressedMessages() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            testee.clear();

            assertThat(testee.isCompressed()).isFalse();
            assertThat(testee.isEmpty()).isTrue();
            assertThat(testee.getNumMessage()).isZero();
            assertThat(testee.getFirstUid()).isEmpty();
            assertThat(testee.getLastUid()).isEmpty();
        }

        @Test
        void compressShouldKeepTheRequestedCountOfUncompressedUids() {
            assertThat(testee.compress(MIN_MESSAGES, 10)).isTrue();

            assertThat(testee.uidsAsInts.size()).isEqualTo(10);
            assertThat(testee.getMsn(uidOfMsn(COUNT - 9))).isEqualTo(NullableMessageSequenceNumber.of(COUNT - 9));
            assertThat(testee.isCompressed()).isTrue();
        }

        @Test
        void compressShouldAllowCompressingAllUids() {
            assertThat(testee.compress(MIN_MESSAGES, 0)).isTrue();

            assertThat(testee.uidsAsInts.isEmpty()).isTrue();
            assertThat(testee.getLastUid()).contains(uidOfMsn(COUNT));
            assertThat(testee.getNumMessage()).isEqualTo(COUNT);
            testee.addUid(MessageUid.of(2L * COUNT + 2));
            assertThat(testee.getMsn(MessageUid.of(2L * COUNT + 2))).isEqualTo(NullableMessageSequenceNumber.of(COUNT + 1));
            assertThat(testee.isCompressed()).isTrue();
            assertThat(testee.getUid(COUNT)).contains(uidOfMsn(COUNT));
            assertThat(testee.isCompressed()).isFalse();
        }

        @Test
        void compressShouldHonourTheMinimumCount() {
            assertThat(testee.compress(COUNT + 1, TAIL_SIZE)).isFalse();
            assertThat(testee.isCompressionCandidate(COUNT + 1)).isFalse();
            assertThat(testee.compress(COUNT, TAIL_SIZE)).isTrue();
        }

        @Test
        void compressShouldRejectANegativeTail() {
            assertThatThrownBy(() -> testee.compress(MIN_MESSAGES, -1))
                .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void compressShouldRejectATailNotBelowTheMinimumCount() {
            assertThatThrownBy(() -> testee.compress(TAIL_SIZE, TAIL_SIZE))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(testee.isCompressed()).isFalse();
        }

        @Test
        void compressShouldNotCompressTwice() {
            assertThat(testee.compress(MIN_MESSAGES, TAIL_SIZE)).isTrue();
            testee.getMsn(uidOfMsn(1));

            assertThat(testee.compress(MIN_MESSAGES, TAIL_SIZE)).isFalse();
            assertThat(testee.isCompressed()).isFalse();
        }

        @Test
        void largeUncompressedMappingsShouldBeCompressionCandidates() {
            assertThat(testee.isCompressionCandidate(MIN_MESSAGES)).isTrue();
        }

        @Test
        void compressedMappingsShouldNotBeCompressionCandidates() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);

            assertThat(testee.isCompressionCandidate(MIN_MESSAGES)).isFalse();
        }

        @Test
        void decompressedMappingsShouldNotBeCompressionCandidates() {
            testee.compress(MIN_MESSAGES, TAIL_SIZE);
            testee.getMsn(uidOfMsn(1));

            assertThat(testee.isCompressionCandidate(MIN_MESSAGES)).isFalse();
        }

        @Test
        void smallMappingsShouldNotBeCompressionCandidates() {
            assertThat(new UidMsnConverter().isCompressionCandidate(MIN_MESSAGES)).isFalse();
        }

        @Test
        void concurrentAccessesShouldReadConsistentValuesWhileCompressing() throws Exception {
            ConcurrentTestRunner.builder()
                .operation((threadNumber, step) -> {
                    if (threadNumber == 0) {
                        testee.compress(MIN_MESSAGES, TAIL_SIZE);
                        return;
                    }
                    int msn = 1 + (threadNumber * 7919 + step * 104729) % COUNT;
                    assertThat(testee.getUid(msn)).contains(uidOfMsn(msn));
                    assertThat(testee.getMsn(uidOfMsn(msn))).isEqualTo(NullableMessageSequenceNumber.of(msn));
                })
                .threadCount(8)
                .operationCount(500)
                .runSuccessfullyWithin(Duration.ofSeconds(30));
        }
    }

    /**
     * Applies the same random operations to a compressed and an uncompressed converter and asserts they answer the same.
     */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20})
    void compressionShouldNotChangeAnyAnswer(long seed) {
        Random random = new Random(seed);
        UidMsnConverter reference = new UidMsnConverter();
        int initialCount = MIN_MESSAGES + random.nextInt(3 * MIN_MESSAGES);
        int holePercent = random.nextInt(60);
        List<MessageUid> initial = new ArrayList<>();
        long nextUid = 1;
        while (initial.size() < initialCount) {
            if (random.nextInt(100) >= holePercent) {
                initial.add(MessageUid.of(nextUid));
            }
            nextUid += 1 + (random.nextInt(1000) == 0 ? random.nextInt(100_000) : 0);
        }
        Collections.shuffle(initial, random);
        testee.addAll(initial);
        reference.addAll(initial);

        for (int step = 0; step < 3000; step++) {
            int size = reference.getNumMessage();
            int operation = random.nextInt(100);
            if (operation < 5) {
                testee.compress(MIN_MESSAGES, TAIL_SIZE);
            } else if (operation < 20) {
                MessageUid added = MessageUid.of(nextUid);
                nextUid += 1 + random.nextInt(3);
                testee.addUid(added);
                reference.addUid(added);
            } else if (operation < 25) {
                int bound = (int) nextUid + 10;
                List<MessageUid> added = IntStream.range(0, 1 + random.nextInt(5))
                    .mapToObj(i -> MessageUid.of(1 + (long) random.nextInt(bound)))
                    .collect(ImmutableList.toImmutableList());
                testee.addAll(added);
                reference.addAll(added);
            } else if (operation < 40) {
                MessageUid removed = recentBiased(random, reference, size);
                assertThat(testee.getAndRemove(removed)).isEqualTo(reference.getAndRemove(removed));
            } else if (operation < 42) {
                MessageUid removed = MessageUid.of(1 + random.nextInt((int) nextUid));
                testee.remove(removed);
                reference.remove(removed);
            } else if (operation < 75) {
                MessageUid uid = random.nextInt(20) != 0 ? recentBiased(random, reference, size) : MessageUid.of(1 + random.nextInt((int) nextUid + 10));
                assertThat(testee.getMsn(uid)).isEqualTo(reference.getMsn(uid));
            } else if (operation < 99) {
                int msn = random.nextInt(20) != 0 ? size - random.nextInt(Math.max(1, Math.min(size, TAIL_SIZE / 2))) : random.nextInt(size + 3) - 1;
                assertThat(testee.getUid(msn)).isEqualTo(reference.getUid(msn));
            } else {
                assertThat(testee.allUids()).isEqualTo(reference.allUids());
            }
            assertThat(testee.getNumMessage()).isEqualTo(reference.getNumMessage());
            assertThat(testee.getFirstUid()).isEqualTo(reference.getFirstUid());
            assertThat(testee.getLastUid()).isEqualTo(reference.getLastUid());
            assertThat(testee.isEmpty()).isEqualTo(reference.isEmpty());
        }
        assertThat(testee.allUids()).isEqualTo(reference.allUids());
    }

    // Mostly the latest messages, as clients mostly work on them
    private MessageUid recentBiased(Random random, UidMsnConverter reference, int size) {
        if (size == 0) {
            return MessageUid.of(1);
        }
        int msn = random.nextInt(50) == 0 ? 1 + random.nextInt(size) : size - random.nextInt(Math.min(size, 50));
        return reference.getUid(msn).orElseThrow();
    }

    private Map<Integer, MessageUid> mapTesteeInternalDataToMsnByUid() {
        ImmutableMap.Builder<Integer, MessageUid> result = ImmutableMap.builder();
        if (testee.usesInts) {
            for (int i = 0; i < testee.uidsAsInts.size(); i++) {
                result.put(i + 1, MessageUid.of(testee.uidsAsInts.get(i)));
            }
            return result.build();
        }
        for (int i = 0; i < testee.uids.size(); i++) {
            result.put(i + 1, MessageUid.of(testee.uids.get(i)));
        }
        return result.build();
    }

}