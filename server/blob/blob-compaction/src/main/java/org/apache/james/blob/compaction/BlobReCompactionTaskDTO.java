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

import org.apache.james.blob.api.BucketName;
import org.apache.james.json.DTOModule;
import org.apache.james.server.task.json.dto.TaskDTO;
import org.apache.james.server.task.json.dto.TaskDTOModule;

public record BlobReCompactionTaskDTO(String type, String bucketName, int family, long generation) implements TaskDTO {
    public static TaskDTOModule<BlobReCompactionTask, BlobReCompactionTaskDTO> module(ReCompaction compaction) {
        return DTOModule.forDomainObject(BlobReCompactionTask.class)
            .convertToDTO(BlobReCompactionTaskDTO.class)
            .toDomainObjectConverter(dto -> new BlobReCompactionTask(compaction,
                new CompactionTarget(BucketName.of(dto.bucketName), dto.family, dto.generation)))
            .toDTOConverter((domain, type) -> new BlobReCompactionTaskDTO(type, domain.target().bucketName().asString(),
                domain.target().family(), domain.target().generation()))
            .typeName(BlobReCompactionTask.TASK_TYPE.asString())
            .withFactory(TaskDTOModule::new);
    }

    @Override
    public String getType() {
        return type;
    }
}
