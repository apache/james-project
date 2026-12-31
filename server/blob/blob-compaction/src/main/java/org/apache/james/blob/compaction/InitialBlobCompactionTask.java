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

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import org.apache.james.task.Task;
import org.apache.james.task.TaskExecutionDetails;
import org.apache.james.task.TaskType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

import reactor.core.publisher.Mono;

public class InitialBlobCompactionTask implements Task {
    public static final TaskType TASK_TYPE = TaskType.of("InitialBlobCompactionTask");
    private static final Logger LOGGER = LoggerFactory.getLogger(InitialBlobCompactionTask.class);

    public record Details(CompactionTarget target, InitialCompaction.Result result, Instant timestamp)
        implements TaskExecutionDetails.AdditionalInformation {
    }

    private final InitialCompaction compaction;
    private final CompactionTarget target;
    private final Clock clock;
    private final InitialCompaction.Counters counters = new InitialCompaction.Counters();

    public InitialBlobCompactionTask(InitialCompaction compaction, CompactionTarget target) {
        this(compaction, target, Clock.systemUTC());
    }

    @VisibleForTesting
    InitialBlobCompactionTask(InitialCompaction compaction, CompactionTarget target, Clock clock) {
        this.compaction = compaction;
        this.target = target;
        this.clock = clock;
    }

    public CompactionTarget target() {
        return target;
    }

    @Override
    public TaskType type() {
        return TASK_TYPE;
    }

    @Override
    public Mono<Result> runAsync() {
        return Mono.defer(() -> compaction.compact(target, counters))
            .map(result -> result.failedReferenceUpdates() == 0 ? Result.COMPLETED : Result.PARTIAL)
            .onErrorResume(error -> {
                LOGGER.error("Compaction failed for {}", target, error);
                return Mono.just(Result.PARTIAL);
            });
    }

    @Override
    public Optional<TaskExecutionDetails.AdditionalInformation> details() {
        return Optional.of(new Details(target, counters.result(), clock.instant()));
    }
}
