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

package org.apache.james.blob.objectstorage.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.BlobStoreContract;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.DeduplicationBlobStoreContract;
import org.apache.james.blob.api.ObjectNotFoundException;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.metrics.api.NoopGaugeRegistry;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.server.blob.deduplication.BlobStoreFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@ExtendWith(DockerAwsS3Extension.class)
class S3PrefixAndNamespaceTest implements BlobStoreContract, DeduplicationBlobStoreContract {
    private static BlobStore testee;
    private static S3BlobStoreDAO s3BlobStoreDAO;
    private static S3ClientFactory s3ClientFactory;

    @BeforeAll
    static void setUpClass(DockerAwsS3Container dockerAwsS3) {
        AwsS3AuthConfiguration authConfiguration = AwsS3AuthConfiguration.builder()
                .endpoint(dockerAwsS3.getEndpoint())
                .accessKeyId(DockerAwsS3Container.ACCESS_KEY_ID)
                .secretKey(DockerAwsS3Container.SECRET_ACCESS_KEY)
                .build();

        S3BlobStoreConfiguration s3Configuration = S3BlobStoreConfiguration.builder()
                .authConfiguration(authConfiguration)
                .region(dockerAwsS3.dockerAwsS3().region())
                .defaultBucketName(BucketName.of("namespace"))
                .bucketPrefix("prefix")
                .build();

        s3ClientFactory = new S3ClientFactory(s3Configuration, new RecordingMetricFactory(), new NoopGaugeRegistry());
        s3BlobStoreDAO = new S3BlobStoreDAO(s3ClientFactory, s3Configuration, new PlainBlobId.Factory(), S3RequestOption.DEFAULT);
        testee = createBlobStore(s3BlobStoreDAO);
    }

    @Override
    public BlobStore createBlobStore() {
        return createBlobStore(s3BlobStoreDAO);
    }

    private static BlobStore createBlobStore(S3BlobStoreDAO s3BlobStoreDAO) {
        return BlobStoreFactory.builder()
                .blobStoreDAO(s3BlobStoreDAO)
                .blobIdFactory(new PlainBlobId.Factory())
                .bucket(BucketName.of("namespace"))
                .deduplication();
    }

    @AfterEach
    void tearDown() {
        s3BlobStoreDAO.deleteAllBuckets().block();
    }

    @AfterAll
    static void tearDownClass() {
        s3ClientFactory.close();
    }

    @Override
    public BlobStore testee() {
        return testee;
    }

    @Override
    public BlobId.Factory blobIdFactory() {
        return new PlainBlobId.Factory();
    }

    @Test
    void listBlobsShouldReturnBlobsOfTheNamespaceBucket() {
        BucketName bucketName = BucketName.of("namespace");
        BlobId blobId = new PlainBlobId.Factory().of("blob-1");
        Mono.from(s3BlobStoreDAO.save(bucketName, blobId, BlobStoreDAO.BytesBlob.of("content"))).block();

        assertThat(Flux.from(s3BlobStoreDAO.listBlobs(bucketName)).collectList().block())
            .containsExactly(blobId);
        assertThat(Flux.from(s3BlobStoreDAO.listBlobs(bucketName, "blob-")).collectList().block())
            .containsExactly(blobId);
    }

    @Test
    void deleteSeveralBlobsShouldDeleteBlobsOfTheNamespaceBucket() {
        BucketName bucketName = BucketName.of("namespace");
        BlobId blobId1 = new PlainBlobId.Factory().of("blob-1");
        BlobId blobId2 = new PlainBlobId.Factory().of("blob-2");
        Mono.from(s3BlobStoreDAO.save(bucketName, blobId1, BlobStoreDAO.BytesBlob.of("content"))).block();
        Mono.from(s3BlobStoreDAO.save(bucketName, blobId2, BlobStoreDAO.BytesBlob.of("content"))).block();

        Mono.from(s3BlobStoreDAO.delete(bucketName, ImmutableList.of(blobId1, blobId2))).block();

        assertThatThrownBy(() -> Mono.from(s3BlobStoreDAO.readBytes(bucketName, blobId1)).block())
            .isInstanceOf(ObjectNotFoundException.class);
        assertThatThrownBy(() -> Mono.from(s3BlobStoreDAO.readBytes(bucketName, blobId2)).block())
            .isInstanceOf(ObjectNotFoundException.class);
    }

    @Test
    void listBlobsShouldReturnBlobsOfAPrefixedBucket() {
        BucketName bucketName = BucketName.of("other");
        BlobId blobId = new PlainBlobId.Factory().of("blob-1");
        Mono.from(s3BlobStoreDAO.save(bucketName, blobId, BlobStoreDAO.BytesBlob.of("content"))).block();

        assertThat(Flux.from(s3BlobStoreDAO.listBlobs(bucketName)).collectList().block())
            .containsExactly(blobId);
        assertThat(Flux.from(s3BlobStoreDAO.listBlobs(bucketName, "blob-")).collectList().block())
            .containsExactly(blobId);
    }

    @Test
    void deleteSeveralBlobsShouldDeleteBlobsOfAPrefixedBucket() {
        BucketName bucketName = BucketName.of("other");
        BlobId blobId1 = new PlainBlobId.Factory().of("blob-1");
        BlobId blobId2 = new PlainBlobId.Factory().of("blob-2");
        Mono.from(s3BlobStoreDAO.save(bucketName, blobId1, BlobStoreDAO.BytesBlob.of("content"))).block();
        Mono.from(s3BlobStoreDAO.save(bucketName, blobId2, BlobStoreDAO.BytesBlob.of("content"))).block();

        Mono.from(s3BlobStoreDAO.delete(bucketName, ImmutableList.of(blobId1, blobId2))).block();

        assertThatThrownBy(() -> Mono.from(s3BlobStoreDAO.readBytes(bucketName, blobId1)).block())
            .isInstanceOf(ObjectNotFoundException.class);
        assertThatThrownBy(() -> Mono.from(s3BlobStoreDAO.readBytes(bucketName, blobId2)).block())
            .isInstanceOf(ObjectNotFoundException.class);
    }
}
