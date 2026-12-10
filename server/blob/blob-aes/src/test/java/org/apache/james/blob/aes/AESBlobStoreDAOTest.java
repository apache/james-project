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

package org.apache.james.blob.aes;

import static org.apache.james.blob.api.BlobStoreDAOFixture.ELEVEN_KILOBYTES;
import static org.apache.james.blob.api.BlobStoreDAOFixture.SHORT_BYTEARRAY;
import static org.apache.james.blob.api.BlobStoreDAOFixture.TEST_BLOB_ID;
import static org.apache.james.blob.api.BlobStoreDAOFixture.TEST_BUCKET_NAME;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;

import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BlobStoreDAOContract;
import org.apache.james.blob.api.MetadataAwareBlobStoreDAOContract;
import org.apache.james.blob.memory.MemoryBlobStoreDAO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import reactor.core.publisher.Mono;

class AESBlobStoreDAOTest implements BlobStoreDAOContract, MetadataAwareBlobStoreDAOContract {
    private static final String SAMPLE_SALT = "c603a7327ee3dcbc031d8d34b1096c605feca5e1";
    private static final CryptoConfig CRYPTO_CONFIG = CryptoConfig.builder()
        .salt(SAMPLE_SALT)
        .password("testing".toCharArray())
        .build();

    private AESBlobStoreDAO testee;
    private MemoryBlobStoreDAO underlying;

    @BeforeEach
    void setUp() {
        underlying = new MemoryBlobStoreDAO();
        testee = new AESBlobStoreDAO(underlying, CRYPTO_CONFIG);
    }

    @Override
    public BlobStoreDAO testee() {
        return testee;
    }

    @Test
    void underlyingDataShouldBeEncrypted() {
        Mono.from(testee.save(TEST_BUCKET_NAME, TEST_BLOB_ID, SHORT_BYTEARRAY)).block();

        byte[] bytes = Mono.from(underlying.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block().payload();

        assertThat(bytes).isNotEqualTo(SHORT_BYTEARRAY);
    }

    @Test
    void underlyingDataShouldBeEncryptedWhenUsingStream() {
        Mono.from(testee.save(TEST_BUCKET_NAME, TEST_BLOB_ID, SHORT_BYTEARRAY.asInputStream())).block();

        byte[] bytes = Mono.from(underlying.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block().payload();

        assertThat(bytes).isNotEqualTo(SHORT_BYTEARRAY);
    }

    @Test
    void underlyingDataShouldBeEncryptedWhenUsingByteSource() {
        Mono.from(testee.save(TEST_BUCKET_NAME, TEST_BLOB_ID, SHORT_BYTEARRAY.asByteSource())).block();

        byte[] bytes = Mono.from(underlying.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block().payload();

        assertThat(bytes).isNotEqualTo(SHORT_BYTEARRAY);
    }

    @Test
    void readShouldFailRatherThanTruncateWhenBlobExceedsMaximumSize() {
        AESBlobStoreDAO limitedTestee = new AESBlobStoreDAO(underlying, CRYPTO_CONFIG, SHORT_BYTEARRAY.payload().length - 1);
        Mono.from(limitedTestee.save(TEST_BUCKET_NAME, TEST_BLOB_ID, SHORT_BYTEARRAY)).block();

        assertThatThrownBy(() -> limitedTestee.read(TEST_BUCKET_NAME, TEST_BLOB_ID).payload().readAllBytes())
            .hasStackTraceContaining("maximum blob size");
    }

    @Test
    void readReactiveShouldFailRatherThanTruncateWhenBlobExceedsMaximumSize() {
        AESBlobStoreDAO limitedTestee = new AESBlobStoreDAO(underlying, CRYPTO_CONFIG, SHORT_BYTEARRAY.payload().length - 1);
        Mono.from(limitedTestee.save(TEST_BUCKET_NAME, TEST_BLOB_ID, SHORT_BYTEARRAY)).block();

        assertThatThrownBy(() -> Mono.from(limitedTestee.readReactive(TEST_BUCKET_NAME, TEST_BLOB_ID)).block().payload().readAllBytes())
            .hasStackTraceContaining("maximum blob size");
    }

    @Test
    void readBytesShouldFailRatherThanTruncateWhenBlobExceedsMaximumSize() {
        AESBlobStoreDAO limitedTestee = new AESBlobStoreDAO(underlying, CRYPTO_CONFIG, SHORT_BYTEARRAY.payload().length - 1);
        Mono.from(limitedTestee.save(TEST_BUCKET_NAME, TEST_BLOB_ID, SHORT_BYTEARRAY)).block();

        assertThatThrownBy(() -> Mono.from(limitedTestee.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block())
            .hasStackTraceContaining("maximum blob size");
    }

    @Test
    void readShouldSucceedWhenBlobSizeEqualsMaximumSize() throws Exception {
        AESBlobStoreDAO limitedTestee = new AESBlobStoreDAO(underlying, CRYPTO_CONFIG, SHORT_BYTEARRAY.payload().length);
        Mono.from(limitedTestee.save(TEST_BUCKET_NAME, TEST_BLOB_ID, SHORT_BYTEARRAY)).block();

        assertThat(limitedTestee.read(TEST_BUCKET_NAME, TEST_BLOB_ID).payload().readAllBytes())
            .isEqualTo(SHORT_BYTEARRAY.payload());
    }

    @Test
    void readShouldFailWhenCiphertextIsTruncatedAtASegmentBoundary() {
        Mono.from(testee.save(TEST_BUCKET_NAME, TEST_BLOB_ID, ELEVEN_KILOBYTES)).block();
        byte[] ciphertext = Mono.from(underlying.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block().payload();
        Mono.from(underlying.save(TEST_BUCKET_NAME, TEST_BLOB_ID,
            BlobStoreDAO.BytesBlob.of(Arrays.copyOf(ciphertext, PBKDF2StreamingAeadFactory.SEGMENT_SIZE)))).block();

        assertThatThrownBy(() -> testee.read(TEST_BUCKET_NAME, TEST_BLOB_ID).payload().readAllBytes())
            .isNotNull();
    }

    @Test
    void readBytesShouldFailWhenCiphertextIsTruncatedAtASegmentBoundary() {
        Mono.from(testee.save(TEST_BUCKET_NAME, TEST_BLOB_ID, ELEVEN_KILOBYTES)).block();
        byte[] ciphertext = Mono.from(underlying.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block().payload();
        Mono.from(underlying.save(TEST_BUCKET_NAME, TEST_BLOB_ID,
            BlobStoreDAO.BytesBlob.of(Arrays.copyOf(ciphertext, PBKDF2StreamingAeadFactory.SEGMENT_SIZE)))).block();

        assertThatThrownBy(() -> Mono.from(testee.readBytes(TEST_BUCKET_NAME, TEST_BLOB_ID)).block())
            .isNotNull();
    }

    @Override
    @Disabled("Not supported by the Memory blob store")
    public void listBucketsShouldReturnBucketsWithNoBlob() {

    }
}