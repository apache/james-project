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

import java.time.Instant;

import org.apache.james.blob.api.BucketName;
import org.apache.james.json.DTOModule;
import org.apache.james.server.task.json.dto.AdditionalInformationDTO;
import org.apache.james.server.task.json.dto.AdditionalInformationDTOModule;

public record InitialBlobCompactionTaskAdditionalInformationDTO(String type, Instant timestamp, String bucketName, int family, long generation,
    long packableBlobs, long packedBlobs, long chunksWritten, long failedReferenceUpdates) implements AdditionalInformationDTO {

    public static final AdditionalInformationDTOModule<InitialBlobCompactionTask.Details, InitialBlobCompactionTaskAdditionalInformationDTO> SERIALIZATION_MODULE =
        DTOModule.forDomainObject(InitialBlobCompactionTask.Details.class)
            .convertToDTO(InitialBlobCompactionTaskAdditionalInformationDTO.class)
            .toDomainObjectConverter(dto -> new InitialBlobCompactionTask.Details(
                new CompactionTarget(BucketName.of(dto.bucketName), dto.family, dto.generation),
                new InitialCompaction.Result(dto.packableBlobs, dto.packedBlobs, dto.chunksWritten, dto.failedReferenceUpdates), dto.timestamp))
            .toDTOConverter((domain, type) -> new InitialBlobCompactionTaskAdditionalInformationDTO(type, domain.timestamp(),
                domain.target().bucketName().asString(), domain.target().family(), domain.target().generation(),
                domain.result().packableBlobs(), domain.result().packedBlobs(), domain.result().chunksWritten(), domain.result().failedReferenceUpdates()))
            .typeName(InitialBlobCompactionTask.TASK_TYPE.asString())
            .withFactory(AdditionalInformationDTOModule::new);

    @Override
    public String getType() {
        return type;
    }

    @Override
    public Instant getTimestamp() {
        return timestamp;
    }
}
