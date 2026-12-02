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

package org.apache.james.blob.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import jakarta.mail.internet.MimeMessage;

import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.PlainBlobId;
import org.apache.james.blob.api.Store;
import org.apache.james.server.core.MimeMessageWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.reactivestreams.Publisher;

import com.google.common.collect.ImmutableMap;

import reactor.core.Disposable;
import reactor.core.publisher.Mono;

/**
 * Blob parts bigger than {@link Store#FILE_THRESHOLD} are copied into temporary files
 * that must always be deleted, whatever the outcome of the read.
 */
class MimeMessageStoreTemporaryFilesTest {
    private static final PlainBlobId.Factory BLOB_ID_FACTORY = new PlainBlobId.Factory();
    private static final BlobId HEADER_BLOB_ID = BLOB_ID_FACTORY.of("header");
    private static final BlobId BODY_BLOB_ID = BLOB_ID_FACTORY.of("body");
    private static final MimeMessagePartsId PARTS_ID = MimeMessagePartsId.builder()
        .headerBlobId(HEADER_BLOB_ID)
        .bodyBlobId(BODY_BLOB_ID)
        .build();
    private static final byte[] HEADER = ("Subject: big\r\nX-Padding: " + "a".repeat(2 * Store.FILE_THRESHOLD) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BODY = "b".repeat(2 * Store.FILE_THRESHOLD).getBytes(StandardCharsets.US_ASCII);

    @TempDir
    Path tmpDir;
    private String originalTmpDir;
    private CountDownLatch headerRead;

    @BeforeEach
    void setUp() {
        originalTmpDir = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", tmpDir.toString());
        headerRead = new CountDownLatch(1);
    }

    @AfterEach
    void tearDown() {
        System.setProperty("java.io.tmpdir", originalTmpDir);
    }

    @Test
    void readThenDisposeShouldDeleteTemporaryFiles() throws Exception {
        Store<MimeMessage, MimeMessagePartsId> testee = store(ImmutableMap.of(
            HEADER_BLOB_ID, Mono.fromCallable(() -> trackedStream(HEADER)),
            BODY_BLOB_ID, Mono.fromCallable(() -> new ByteArrayInputStream(BODY))));

        MimeMessage message = testee.read(PARTS_ID).block();
        assertThat(temporaryFiles()).hasSize(2);

        ((MimeMessageWrapper) message).dispose();

        assertThat(temporaryFiles()).isEmpty();
    }

    @Test
    void cancelledReadShouldDeleteTemporaryFilesOfAlreadyReadParts() throws Exception {
        Store<MimeMessage, MimeMessagePartsId> testee = store(ImmutableMap.of(
            HEADER_BLOB_ID, Mono.fromCallable(() -> trackedStream(HEADER)),
            BODY_BLOB_ID, Mono.never()));

        Disposable subscription = testee.read(PARTS_ID).subscribe();
        assertThat(headerRead.await(10, TimeUnit.SECONDS)).isTrue();
        awaitTemporaryFileCount(1);

        subscription.dispose();

        awaitTemporaryFileCount(0);
    }

    @Test
    void failedReadShouldDeleteTemporaryFilesOfAlreadyReadParts() throws Exception {
        Store<MimeMessage, MimeMessagePartsId> testee = store(ImmutableMap.of(
            HEADER_BLOB_ID, Mono.fromCallable(() -> trackedStream(HEADER)),
            BODY_BLOB_ID, Mono.delay(Duration.ofMillis(100))
                .then(Mono.error(new RuntimeException("boom")))));

        assertThatThrownBy(() -> testee.read(PARTS_ID).block())
            .hasMessage("boom");

        assertThat(headerRead.getCount()).isZero();
        awaitTemporaryFileCount(0);
    }

    private InputStream trackedStream(byte[] bytes) {
        return new FilterInputStream(new ByteArrayInputStream(bytes)) {
            @Override
            public void close() throws IOException {
                super.close();
                headerRead.countDown();
            }
        };
    }

    private Store<MimeMessage, MimeMessagePartsId> store(Map<BlobId, Publisher<InputStream>> blobs) {
        BlobStore blobStore = (BlobStore) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{BlobStore.class},
            (proxy, method, args) -> {
                if (method.getName().equals("readReactive")) {
                    return blobs.get((BlobId) args[1]);
                }
                throw new UnsupportedOperationException(method.getName());
            });
        return new Store.Impl<>(new MimeMessagePartsId.Factory(), message -> Stream.empty(),
            new MimeMessageStore.MimeMessageDecoder(), blobStore, BucketName.DEFAULT);
    }

    private File[] temporaryFiles() {
        return tmpDir.toFile().listFiles((dir, name) -> name.startsWith("FileBackedOutputStream"));
    }

    private void awaitTemporaryFileCount(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (temporaryFiles().length != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(temporaryFiles()).hasSize(expected);
    }
}
