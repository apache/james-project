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

package org.apache.james.webadmin.routes;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobIdUpdater;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.compaction.BlobReCompactionTaskAdditionalInformationDTO;
import org.apache.james.blob.compaction.CompactionConfiguration;
import org.apache.james.blob.compaction.InitialBlobCompactionTaskAdditionalInformationDTO;
import org.apache.james.blob.compaction.InitialCompaction;
import org.apache.james.blob.compaction.ReCompaction;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.apache.james.json.DTOConverter;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;
import org.apache.james.task.Hostname;
import org.apache.james.task.MemoryTaskManager;
import org.apache.james.webadmin.WebAdminServer;
import org.apache.james.webadmin.WebAdminUtils;
import org.apache.james.webadmin.utils.JsonTransformer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.restassured.RestAssured;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class BlobCompactionRoutesTest {
    private static final GenerationAwareBlobId.Configuration GENERATIONS = GenerationAwareBlobId.Configuration.DEFAULT;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final long CURRENT_GENERATION = CLOCK.instant().getEpochSecond() / GENERATIONS.getDuration().toSeconds();

    private final Sinks.One<BlobIdUpdater> updater = Sinks.one();
    private WebAdminServer server;
    private MemoryTaskManager taskManager;

    @BeforeEach
    void setUp() {
        taskManager = new MemoryTaskManager(new Hostname("compaction-test"));
        MemoryBlobStoreDAO store = new MemoryBlobStoreDAO();
        PlainBlobId.Factory ids = new PlainBlobId.Factory();
        BlobIdUpdater.Factory updaterFactory = (predicate, observer) -> updater.asMono();
        InitialCompaction initial = new InitialCompaction(store, ids, updaterFactory, GENERATIONS, CLOCK, CompactionConfiguration.DEFAULT);
        ReCompaction reCompaction = new ReCompaction(store, ids, updaterFactory, GENERATIONS, CLOCK, CompactionConfiguration.DEFAULT);
        JsonTransformer transformer = new JsonTransformer();
        server = WebAdminUtils.createWebAdminServer(
            new BlobCompactionRoutes(initial, reCompaction, GENERATIONS, BucketName.DEFAULT, CLOCK, taskManager, transformer),
            new TasksRoutes(taskManager, transformer, DTOConverter.of(InitialBlobCompactionTaskAdditionalInformationDTO.SERIALIZATION_MODULE,
                BlobReCompactionTaskAdditionalInformationDTO.SERIALIZATION_MODULE))).start();
        RestAssured.requestSpecification = WebAdminUtils.buildRequestSpecification(server).build();
    }

    @AfterEach
    void stop() {
        releaseUpdater();
        server.destroy();
        taskManager.stop();
    }

    @ParameterizedTest
    @ValueSource(strings = {"generation=1", "action=unknown&generation=1", "action=initial-compaction",
        "action=re-compaction&generation=text", "action=initial-compaction&generation=-1",
        "action=re-compaction&generation=1&family=0", "action=initial-compaction&generation=1&family=text",
        "action=re-compaction&generation=9223372036854775807"})
    void shouldRejectInvalidTargets(String query) {
        given().post("/blobs?" + query).then().statusCode(400);
    }

    @Test
    void shouldRejectActiveGeneration() {
        given().queryParam("action", "initial-compaction").queryParam("generation", CURRENT_GENERATION)
            .post("/blobs").then().statusCode(400);
    }

    @Test
    void shouldRejectAnotherCompactionWhileOneIsPending() {
        given().queryParam("action", "initial-compaction").queryParam("generation", 1)
            .post("/blobs").then().statusCode(201);
        given().queryParam("action", "re-compaction").queryParam("generation", 2)
            .post("/blobs").then().statusCode(409);
    }

    @ParameterizedTest
    @ValueSource(strings = {"initial-compaction", "re-compaction"})
    void shouldSubmitAndComplete(String action) {
        releaseUpdater();
        String id = given().queryParam("action", action).queryParam("generation", 1)
            .post("/blobs").then().statusCode(201).body("taskId", notNullValue()).extract().path("taskId");

        given().get("/tasks/" + id + "/await").then().statusCode(200)
            .body("status", is("completed"))
            .body("additionalInformation.family", is(GENERATIONS.getFamily()))
            .body("additionalInformation.generation", is(1))
            .body("additionalInformation.failedReferenceUpdates", is(0));
    }

    private void releaseUpdater() {
        updater.tryEmitValue(new BlobIdUpdater() {
            @Override
            public Mono<Void> replaceReferences(BlobId oldId, BlobId newId) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> cleanup() {
                return Mono.empty();
            }
        });
    }
}
