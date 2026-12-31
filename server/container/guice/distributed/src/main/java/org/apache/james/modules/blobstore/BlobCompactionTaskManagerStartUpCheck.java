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

package org.apache.james.modules.blobstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import jakarta.inject.Inject;

import org.apache.james.lifecycle.api.StartUpCheck;
import org.apache.james.task.eventsourcing.distributed.RabbitMQWorkQueueConfiguration;

import com.google.common.annotations.VisibleForTesting;

public class BlobCompactionTaskManagerStartUpCheck implements StartUpCheck {
    public static final String CHECK_NAME = "BlobCompactionTaskManagerStartUpCheck";
    static final String SINGLE_ACTIVE_PROPERTY = "james.task.rabbitmq.singleActive.enabled";
    static final String QOS_PROPERTY = "james.task.rabbitmq.qos";

    private final Optional<RabbitMQWorkQueueConfiguration> workQueueConfiguration;
    private final Function<String, String> systemPropertyLookup;

    @Inject
    public BlobCompactionTaskManagerStartUpCheck(Optional<RabbitMQWorkQueueConfiguration> workQueueConfiguration) {
        this(workQueueConfiguration, System::getProperty);
    }

    @VisibleForTesting
    BlobCompactionTaskManagerStartUpCheck(Optional<RabbitMQWorkQueueConfiguration> workQueueConfiguration,
                                          Function<String, String> systemPropertyLookup) {
        this.workQueueConfiguration = workQueueConfiguration;
        this.systemPropertyLookup = systemPropertyLookup;
    }

    @Override
    public CheckResult check() {
        if (workQueueConfiguration.isEmpty()) {
            return CheckResult.builder()
                .checkName(CHECK_NAME)
                .resultType(ResultType.GOOD)
                .build();
        }

        List<String> violations = new ArrayList<>();
        // RabbitMQWorkQueue.declareQueue() still uses SINGLE_ACTIVE even when task.consumption.enabled=false.
        boolean singleActive = Optional.ofNullable(systemPropertyLookup.apply(SINGLE_ACTIVE_PROPERTY))
            .map(Boolean::parseBoolean)
            .orElse(true);
        if (!singleActive) {
            violations.add(SINGLE_ACTIVE_PROPERTY + " must be true");
        }

        if (workQueueConfiguration.get().enabled()) {
            String rawQos = systemPropertyLookup.apply(QOS_PROPERTY);
            if (rawQos != null) {
                try {
                    int qos = Integer.parseInt(rawQos);
                    if (qos > 1) {
                        violations.add(QOS_PROPERTY + " must be <= 1 (was " + qos + ")");
                    }
                } catch (NumberFormatException e) {
                    violations.add(QOS_PROPERTY + " must be an integer <= 1 (was '" + rawQos + "')");
                }
            }
        }

        if (!violations.isEmpty()) {
            return CheckResult.builder()
                .checkName(CHECK_NAME)
                .resultType(ResultType.BAD)
                .description("Blob compaction requires serialized distributed task execution to avoid overlapping passes: "
                    + String.join("; ", violations))
                .build();
        }
        return CheckResult.builder()
            .checkName(CHECK_NAME)
            .resultType(ResultType.GOOD)
            .build();
    }

    @Override
    public String checkName() {
        return CHECK_NAME;
    }
}
