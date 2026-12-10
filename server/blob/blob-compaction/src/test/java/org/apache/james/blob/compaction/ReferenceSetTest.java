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

import static org.apache.james.blob.compaction.CompactionFixture.TARGET;
import static org.apache.james.blob.compaction.CompactionFixture.blobId;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import org.apache.james.blob.api.BlobId;
import org.junit.jupiter.api.Test;

class ReferenceSetTest {
    @Test
    void shouldContainObservedReferences() {
        ReferenceSet testee = referenceSet(1_000, 0.01);

        assertThat(blobIds("referenced", 1_000)).allMatch(testee::mightBeReferenced);
    }

    @Test
    void shouldIgnoreReferencesOutsideTheTarget() {
        ReferenceSet testee = new ReferenceSet(configuration(1_000, 1e-9));
        BlobId otherGeneration = CompactionFixture.BLOB_ID_FACTORY.parse("1_690_other");

        testee.observer(TARGET).accept(otherGeneration);

        assertThat(testee.mightBeReferenced(otherGeneration)).isFalse();
    }

    @Test
    void defaultFalsePositiveRateShouldLetLargeChunksBeDeleted() {
        ReferenceSet testee = referenceSet(100_000, CompactionConfiguration.DEFAULT.referenceFalsePositiveRate());

        // About 0.2 false positives expected: as many dead slots as in a few dozen chunks of the default size.
        assertThat(blobIds("dead", 200_000).stream().filter(testee::mightBeReferenced).count()).isLessThanOrEqualTo(5);
    }

    @Test
    void falsePositivesShouldNotRepeatAcrossPasses() {
        ReferenceSet first = referenceSet(1_000, 0.1);
        ReferenceSet second = referenceSet(1_000, 0.1);

        List<BlobId> falsePositives = blobIds("dead", 10_000).stream().filter(first::mightBeReferenced).toList();

        // About 1000 false positives, of which about 10% are false positives again.
        assertThat(falsePositives).hasSizeGreaterThan(500);
        assertThat(falsePositives.stream().filter(second::mightBeReferenced).count()).isLessThan(falsePositives.size() / 2);
    }

    private static ReferenceSet referenceSet(long references, double falsePositiveRate) {
        ReferenceSet referenceSet = new ReferenceSet(configuration(references, falsePositiveRate));
        Consumer<BlobId> observer = referenceSet.observer(TARGET);
        blobIds("referenced", references).forEach(observer);
        return referenceSet;
    }

    private static CompactionConfiguration configuration(long expectedReferences, double falsePositiveRate) {
        return new CompactionConfiguration(1024, 256, 0.5, 512, expectedReferences, falsePositiveRate, 1);
    }

    private static List<BlobId> blobIds(String prefix, long count) {
        return IntStream.range(0, (int) count).mapToObj(i -> blobId(prefix + i)).toList();
    }
}
