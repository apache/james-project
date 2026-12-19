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

package org.apache.mailet;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.Optional;
import java.util.stream.IntStream;

import jakarta.mail.Flags;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

class StorageDirectiveTest {
    @Test
    void getFlagsShouldHoldTheKeywords() {
        Flags flags = StorageDirective.builder()
            .seen(Optional.of(true))
            .keywords(Optional.of(ImmutableList.of("a", "b")))
            .build()
            .getFlags()
            .get();

        Flags expected = new Flags(Flags.Flag.SEEN);
        expected.add("a");
        expected.add("b");
        assertThat(flags).isEqualTo(expected);
    }

    @Test
    void getFlagsShouldCountOnceTheRepeatedKeywords() {
        ImmutableList<String> keywords = ImmutableList.<String>builder()
            .addAll(Collections.nCopies(1025, "a"))
            .add("b")
            .build();

        assertThat(StorageDirective.builder()
                .keywords(Optional.of(keywords))
                .build()
                .getFlags()
                .get()
                .getUserFlags())
            .containsOnly("a", "b");
    }

    @Test
    void getFlagsShouldLimitTheKeywords() {
        ImmutableList<String> keywords = IntStream.range(0, 1025)
            .mapToObj(i -> "keyword" + i)
            .collect(ImmutableList.toImmutableList());

        assertThat(StorageDirective.builder()
                .keywords(Optional.of(keywords))
                .build()
                .getFlags()
                .get()
                .getUserFlags())
            .hasSize(1024);
    }
}
