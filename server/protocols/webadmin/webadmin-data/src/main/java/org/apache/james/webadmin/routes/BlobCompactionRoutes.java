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

import java.time.Clock;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import jakarta.inject.Inject;
import jakarta.inject.Named;

import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.compaction.BlobReCompactionTask;
import org.apache.james.blob.compaction.CompactionTarget;
import org.apache.james.blob.compaction.InitialBlobCompactionTask;
import org.apache.james.blob.compaction.InitialCompaction;
import org.apache.james.blob.compaction.ReCompaction;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;
import org.apache.james.task.Task;
import org.apache.james.task.TaskExecutionDetails;
import org.apache.james.task.TaskManager;
import org.apache.james.task.TaskManager.Status;
import org.apache.james.task.TaskType;
import org.apache.james.webadmin.Routes;
import org.apache.james.webadmin.tasks.TaskFromRequest;
import org.apache.james.webadmin.utils.ErrorResponder;
import org.apache.james.webadmin.utils.JsonTransformer;
import org.eclipse.jetty.http.HttpStatus;

import com.google.common.base.Preconditions;

import spark.Request;
import spark.Service;

public class BlobCompactionRoutes implements Routes {
    private static final Set<TaskType> COMPACTION_TASK_TYPES = Set.of(
        InitialBlobCompactionTask.TASK_TYPE, BlobReCompactionTask.TASK_TYPE);

    private final InitialCompaction initialCompaction;
    private final ReCompaction reCompaction;
    private final GenerationAwareBlobId.Configuration generations;
    private final BucketName bucket;
    private final Clock clock;
    private final TaskManager taskManager;
    private final JsonTransformer jsonTransformer;

    @Inject
    public BlobCompactionRoutes(InitialCompaction initialCompaction, ReCompaction reCompaction,
                                GenerationAwareBlobId.Configuration generations,
                                @Named(BlobStore.DEFAULT_BUCKET_NAME_QUALIFIER) BucketName bucket,
                                Clock clock, TaskManager taskManager, JsonTransformer jsonTransformer) {
        this.initialCompaction = initialCompaction;
        this.reCompaction = reCompaction;
        this.generations = generations;
        this.bucket = bucket;
        this.clock = clock;
        this.taskManager = taskManager;
        this.jsonTransformer = jsonTransformer;
    }

    @Override
    public String getBasePath() {
        return BlobRoutes.BASE_PATH;
    }

    @Override
    public void define(Service service) {
        TaskFromRequest fromRequest = this::compactionTask;
        service.post(getBasePath(), (request, response) -> {
            // Serialize check-and-submit on this server. Cluster-wide serialization relies on the
            // distributed work queue defaults (james.task.rabbitmq.singleActive.enabled=true,
            // james.task.rabbitmq.qos=1) and can still overlap on disconnects or overrides until
            // the compactedOn age check is in place.
            synchronized (this) {
                return fromRequest.asRoute(taskManager).handle(request, response);
            }
        }, jsonTransformer);
    }

    private Task compactionTask(Request request) {
        String action = Optional.ofNullable(request.queryParams("action")).orElse("");
        CompactionTarget target = target(request);
        Task task = switch (action) {
            case "initial-compaction" -> new InitialBlobCompactionTask(initialCompaction, target);
            case "re-compaction" -> new BlobReCompactionTask(reCompaction, target);
            default -> throw new IllegalArgumentException("'action' must be 'initial-compaction' or 're-compaction'");
        };
        if (compactionPending()) {
            throw ErrorResponder.builder()
                .statusCode(HttpStatus.CONFLICT_409)
                .type(ErrorResponder.ErrorType.WRONG_STATE)
                .message("A blob compaction task is already waiting or running")
                .haltError();
        }
        return task;
    }

    private CompactionTarget target(Request request) {
        String generation = Optional.ofNullable(request.queryParams("generation"))
            .orElseThrow(() -> new IllegalArgumentException("'generation' is required"));
        try {
            int family = Optional.ofNullable(request.queryParams("family"))
                .map(Integer::parseInt)
                .orElse(generations.getFamily());
            CompactionTarget target = new CompactionTarget(bucket, family, Long.parseLong(generation));
            Preconditions.checkArgument(!target.isActive(generations, clock.instant()), "The generation is still active");
            return target;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("'generation' and 'family' must be integers", e);
        }
    }

    private boolean compactionPending() {
        return Stream.of(Status.WAITING, Status.IN_PROGRESS, Status.CANCEL_REQUESTED)
            .flatMap(status -> taskManager.list(status).stream())
            .map(TaskExecutionDetails::getType)
            .anyMatch(COMPACTION_TASK_TYPES::contains);
    }
}
