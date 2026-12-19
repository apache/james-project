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

package org.apache.james.vault.metadata;

import static org.apache.james.vault.DeletedMessageFixture.USERNAME;
import static org.apache.james.vault.metadata.DeletedMessageVaultMetadataFixture.DELETED_MESSAGE;
import static org.apache.james.vault.metadata.DeletedMessageVaultMetadataFixture.OTHER_STORAGE_INFORMATION;
import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.backends.postgres.PostgresDataDefinition;
import org.apache.james.backends.postgres.PostgresExtension;
import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.mailbox.inmemory.InMemoryId;
import org.apache.james.mailbox.inmemory.InMemoryMessageId;
import org.apache.james.vault.dto.DeletedMessageWithStorageInformationConverter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import reactor.core.publisher.Mono;

class PostgresDeletedMessageMetadataVaultTest implements DeletedMessageMetadataVaultContract {
    @RegisterExtension
    static PostgresExtension postgresExtension = PostgresExtension.withoutRowLevelSecurity(
        PostgresDataDefinition.aggregateModules(PostgresDeletedMessageMetadataDataDefinition.MODULE));

    @Override
    public DeletedMessageMetadataVault metadataVault() {
        BlobId.Factory blobIdFactory = new PlainBlobId.Factory();
        InMemoryMessageId.Factory messageIdFactory = new InMemoryMessageId.Factory();
        DeletedMessageWithStorageInformationConverter dtoConverter = new DeletedMessageWithStorageInformationConverter(blobIdFactory,
            messageIdFactory, new InMemoryId.Factory());

        return new PostgresDeletedMessageMetadataVault(postgresExtension.getDefaultPostgresExecutor(),
            new MetadataSerializer(dtoConverter),
            blobIdFactory);
    }

    @Test
    void storeShouldOverrideTheStorageInformationOfTheSameMessageInAnotherBucket() {
        DeletedMessageMetadataVault metadataVault = metadataVault();
        Mono.from(metadataVault.store(DELETED_MESSAGE)).block();

        Mono.from(metadataVault.store(new DeletedMessageWithStorageInformation(DELETED_MESSAGE.getDeletedMessage(), OTHER_STORAGE_INFORMATION))).block();

        assertThat(Mono.from(metadataVault.retrieveStorageInformation(USERNAME, DELETED_MESSAGE.getDeletedMessage().getMessageId())).block())
            .isEqualTo(OTHER_STORAGE_INFORMATION);
    }
}
