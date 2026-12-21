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

import java.time.Clock;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobIdUpdater;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.compaction.BlobReCompactionTaskAdditionalInformationDTO;
import org.apache.james.blob.compaction.BlobReCompactionTaskDTO;
import org.apache.james.blob.compaction.CompactionConfiguration;
import org.apache.james.blob.compaction.InitialBlobCompactionTaskAdditionalInformationDTO;
import org.apache.james.blob.compaction.InitialBlobCompactionTaskDTO;
import org.apache.james.blob.compaction.InitialCompaction;
import org.apache.james.blob.compaction.ReCompaction;
import org.apache.james.modules.blobstore.server.BlobCompactionRoutesModule;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;
import org.apache.james.server.task.json.dto.AdditionalInformationDTO;
import org.apache.james.server.task.json.dto.AdditionalInformationDTOModule;
import org.apache.james.server.task.json.dto.TaskDTO;
import org.apache.james.server.task.json.dto.TaskDTOModule;
import org.apache.james.task.Task;
import org.apache.james.task.TaskExecutionDetails;
import org.apache.james.webadmin.dto.DTOModuleInjections;

import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.multibindings.ProvidesIntoSet;
import com.google.inject.name.Named;

public class BlobCompactionModule extends AbstractModule {
    static final String RAW = "raw";

    private final CompactionConfiguration configuration;

    public BlobCompactionModule(CompactionConfiguration configuration) {
        this.configuration = configuration;
    }

    @Override
    protected void configure() {
        bind(CompactionConfiguration.class).toInstance(configuration);
        install(new BlobCompactionRoutesModule());
    }

    @ProvidesIntoSet
    TaskDTOModule<? extends Task, ? extends TaskDTO> initialTask(InitialCompaction compaction) {
        return InitialBlobCompactionTaskDTO.module(compaction);
    }

    @ProvidesIntoSet
    TaskDTOModule<? extends Task, ? extends TaskDTO> reCompactionTask(ReCompaction compaction) {
        return BlobReCompactionTaskDTO.module(compaction);
    }

    @ProvidesIntoSet
    AdditionalInformationDTOModule<? extends TaskExecutionDetails.AdditionalInformation, ? extends AdditionalInformationDTO> initialDetails() {
        return InitialBlobCompactionTaskAdditionalInformationDTO.SERIALIZATION_MODULE;
    }

    @ProvidesIntoSet
    AdditionalInformationDTOModule<? extends TaskExecutionDetails.AdditionalInformation, ? extends AdditionalInformationDTO> reCompactionDetails() {
        return BlobReCompactionTaskAdditionalInformationDTO.SERIALIZATION_MODULE;
    }

    @Named(DTOModuleInjections.WEBADMIN_DTO)
    @ProvidesIntoSet
    AdditionalInformationDTOModule<? extends TaskExecutionDetails.AdditionalInformation, ? extends AdditionalInformationDTO> webAdminInitialDetails() {
        return initialDetails();
    }

    @Named(DTOModuleInjections.WEBADMIN_DTO)
    @ProvidesIntoSet
    AdditionalInformationDTOModule<? extends TaskExecutionDetails.AdditionalInformation, ? extends AdditionalInformationDTO> webAdminReCompactionDetails() {
        return reCompactionDetails();
    }

    @Provides
    @Singleton
    InitialCompaction initialCompaction(@Named(RAW) BlobStoreDAO raw, BlobId.Factory blobIdFactory,
                                       BlobIdUpdater.Factory updaterFactory, GenerationAwareBlobId.Configuration generations,
                                       Clock clock, CompactionConfiguration config) {
        return new InitialCompaction(raw, blobIdFactory, updaterFactory, generations, clock, config);
    }

    @Provides
    @Singleton
    ReCompaction reCompaction(@Named(RAW) BlobStoreDAO raw, BlobId.Factory blobIdFactory,
                              BlobIdUpdater.Factory updaterFactory, GenerationAwareBlobId.Configuration generations,
                              Clock clock, CompactionConfiguration config) {
        return new ReCompaction(raw, blobIdFactory, updaterFactory, generations, clock, config);
    }
}
