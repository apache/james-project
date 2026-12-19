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

package org.apache.james.mailetcontainer.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import org.apache.james.core.MailAddress;
import org.junit.jupiter.api.Test;

import com.github.fge.lambdas.Throwing;
import com.google.common.collect.ImmutableList;

class MatcherSplitterTest {
    private static final List<MailAddress> ADDRESSES = ImmutableList.of("a@james.org", "A@james.org", "b@james.org", "c@james.org", "c@james.com")
        .stream()
        .map(Throwing.function(MailAddress::new))
        .collect(ImmutableList.toImmutableList());

    @Test
    void withoutMatchedShouldRemoveOneOccurrenceForEachMatchedRecipient() {
        Random random = new Random(42);
        for (int i = 0; i < 10000; i++) {
            List<MailAddress> recipients = randomAddresses(random);
            List<MailAddress> matched = randomAddresses(random);
            List<MailAddress> expected = new ArrayList<>(recipients);
            matched.forEach(expected::remove);

            // Compares the exact case, that MailAddress::equals ignores
            assertThat(MatcherSplitter.withoutMatched(recipients, matched).stream().map(MailAddress::asString))
                .containsExactlyElementsOf(expected.stream().map(MailAddress::asString).toList());
        }
    }

    private static List<MailAddress> randomAddresses(Random random) {
        return IntStream.range(0, random.nextInt(8))
            .mapToObj(i -> ADDRESSES.get(random.nextInt(ADDRESSES.size())))
            .collect(ImmutableList.toImmutableList());
    }
}
