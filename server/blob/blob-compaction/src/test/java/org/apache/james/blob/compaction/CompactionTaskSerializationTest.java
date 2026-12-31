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

import java.time.Clock;
import java.time.Instant;

import org.apache.james.JsonSerializationVerifier;
import org.apache.james.blob.api.BlobIdUpdater;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;
import org.apache.james.util.ClassLoaderUtils;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

class CompactionTaskSerializationTest {
    private static final CompactionTarget TARGET = new CompactionTarget(BucketName.of("mail"), 1, 42);
    private static final Instant TIMESTAMP = Instant.parse("2007-12-03T10:15:30Z");

    private final MemoryBlobStoreDAO store = new MemoryBlobStoreDAO();
    private final PlainBlobId.Factory ids = new PlainBlobId.Factory();
    private final BlobIdUpdater.Factory updater = (predicate, observer) -> Mono.empty();
    private final InitialCompaction initial = new InitialCompaction(store, ids, updater,
        GenerationAwareBlobId.Configuration.DEFAULT, Clock.systemUTC(), CompactionConfiguration.DEFAULT);
    private final ReCompaction reCompaction = new ReCompaction(store, ids, updater,
        GenerationAwareBlobId.Configuration.DEFAULT, Clock.systemUTC(), CompactionConfiguration.DEFAULT);

    @Test
    void shouldSerializeInitialTask() throws Exception {
        JsonSerializationVerifier.dtoModule(InitialBlobCompactionTaskDTO.module(initial))
            .bean(new InitialBlobCompactionTask(initial, TARGET))
            .json(ClassLoaderUtils.getSystemResourceAsString("json/InitialBlobCompactionTask.json"))
            .equalityTester((actual, expected) -> assertThat(actual.target()).isEqualTo(expected.target()))
            .verify();
    }

    @Test
    void shouldSerializeReCompactionTask() throws Exception {
        JsonSerializationVerifier.dtoModule(BlobReCompactionTaskDTO.module(reCompaction))
            .bean(new BlobReCompactionTask(reCompaction, TARGET))
            .json(ClassLoaderUtils.getSystemResourceAsString("json/BlobReCompactionTask.json"))
            .equalityTester((actual, expected) -> assertThat(actual.target()).isEqualTo(expected.target()))
            .verify();
    }

    @Test
    void shouldSerializeInitialDetails() throws Exception {
        JsonSerializationVerifier.dtoModule(InitialBlobCompactionTaskAdditionalInformationDTO.SERIALIZATION_MODULE)
            .bean(new InitialBlobCompactionTask.Details(TARGET, new InitialCompaction.Result(1, 2, 3, 4), TIMESTAMP))
            .json(ClassLoaderUtils.getSystemResourceAsString("json/InitialBlobCompactionTask-details.json"))
            .verify();
    }

    @Test
    void shouldSerializeReCompactionDetails() throws Exception {
        JsonSerializationVerifier.dtoModule(BlobReCompactionTaskAdditionalInformationDTO.SERIALIZATION_MODULE)
            .bean(new BlobReCompactionTask.Details(TARGET, new ReCompaction.Result(1, 2, 3, 4, 5, 6), TIMESTAMP))
            .json(ClassLoaderUtils.getSystemResourceAsString("json/BlobReCompactionTask-details.json"))
            .verify();
    }
}
