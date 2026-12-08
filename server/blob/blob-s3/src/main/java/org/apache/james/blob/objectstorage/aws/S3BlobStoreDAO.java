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

import static org.apache.james.util.ReactorUtils.DEFAULT_CONCURRENCY;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.apache.commons.io.IOUtils;
import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BlobStoreDAO.Blob;
import org.apache.james.blob.api.BlobStoreDAO.BlobMetadata;
import org.apache.james.blob.api.BlobStoreDAO.BlobMetadataValue;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.ObjectNotFoundException;
import org.apache.james.blob.api.ObjectStoreIOException;
import org.apache.james.blob.objectstorage.aws.sse.S3SSECustomerKeyFactory.SSECustomerKey;
import org.apache.james.util.ReactorUtils;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Optional;
import com.google.common.base.Preconditions;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.io.ByteSource;
import com.google.common.io.ByteStreams;
import com.google.common.io.FileBackedOutputStream;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.RetryBackoffSpec;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.core.async.AsyncResponseTransformer;
import software.amazon.awssdk.core.async.SdkPublisher;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.model.Bucket;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListBucketsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;

@Singleton
public class S3BlobStoreDAO implements BlobStoreDAO {

    private static class FileBackedOutputStreamByteSource extends ByteSource {
        private final FileBackedOutputStream stream;
        private final long size;

        private FileBackedOutputStreamByteSource(FileBackedOutputStream stream, long size) {
            Preconditions.checkArgument(size >= 0, "'size' must be positive");
            this.stream = stream;
            this.size = size;
        }

        @Override
        public InputStream openStream() throws IOException {
            return stream.asByteSource().openStream();
        }

        @Override
        public Optional<Long> sizeIfKnown() {
            return Optional.of(size);
        }

        @Override
        public long size() {
            return size;
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(S3BlobStoreDAO.class);
    private static final int CHUNK_SIZE = 1024 * 100;
    private static final int MAX_MULTIPART_UPLOAD_PART_COUNT = 10000;
    private static final int EMPTY_BUCKET_BATCH_SIZE = 1000;
    private static final int FILE_THRESHOLD = 1024 * 100;
    private static final Duration FIRST_BACK_OFF = Duration.ofMillis(100);
    private static final boolean LAZY = false;
    private static final int MAX_RETRIES = 5;
    private static final String ANY_ETAG = "*";
    private static final int CONDITIONAL_REQUEST_CONFLICT_STATUS_CODE = 409;
    private static final String CONDITIONAL_REQUEST_CONFLICT_ERROR_CODE = "ConditionalRequestConflict";
    private static final int PRECONDITION_FAILED_STATUS_CODE = 412;
    private static final String PRECONDITION_FAILED_ERROR_CODE = "PreconditionFailed";

    private static boolean isConditionalRequestConflictResponse(Throwable throwable) {
        return throwable instanceof S3Exception s3Exception
            && s3Exception.statusCode() == CONDITIONAL_REQUEST_CONFLICT_STATUS_CODE
            && s3Exception.awsErrorDetails() != null
            && CONDITIONAL_REQUEST_CONFLICT_ERROR_CODE.equals(s3Exception.awsErrorDetails().errorCode());
    }

    private static boolean isPreconditionFailed(Throwable throwable) {
        return throwable instanceof S3Exception s3Exception
            && s3Exception.statusCode() == PRECONDITION_FAILED_STATUS_CODE
            && s3Exception.awsErrorDetails() != null
            && PRECONDITION_FAILED_ERROR_CODE.equals(s3Exception.awsErrorDetails().errorCode());
    }

    private final BucketNameResolver bucketNameResolver;
    private final S3AsyncClient client;
    private final S3BlobStoreConfiguration configuration;
    private final BlobId.Factory blobIdFactory;
    private final S3RequestOption s3RequestOption;
    private final java.util.Optional<BucketName> fallbackNamespace;

    @Inject
    public S3BlobStoreDAO(S3ClientFactory s3ClientFactory,
                          S3BlobStoreConfiguration configuration,
                          BlobId.Factory blobIdFactory,
                          S3RequestOption s3RequestOption) {
        this.configuration = configuration;
        this.client = s3ClientFactory.get();
        this.blobIdFactory = blobIdFactory;
        this.s3RequestOption = s3RequestOption;
        this.fallbackNamespace = configuration.getFallbackNamespace();

        bucketNameResolver = BucketNameResolver.builder()
            .prefix(configuration.getBucketPrefix())
            .namespace(configuration.getNamespace())
            .build();
    }

    @Override
    public InputStreamBlob read(BucketName bucketName, BlobId blobId) throws ObjectStoreIOException, ObjectNotFoundException {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        FluxResponse response = getObject(resolvedBucketName, blobId)
            .onErrorMap(NoSuchBucketException.class, e -> new ObjectNotFoundException("Bucket not found " + resolvedBucketName.asString(), e))
            .onErrorMap(NoSuchKeyException.class, e -> new ObjectNotFoundException("Blob not found " + blobId.asString() + " in bucket " + resolvedBucketName.asString(), e))
            .block();

        return InputStreamBlob.of(
            ReactorUtils.toInputStream(response.flux),
            asBlobMetadata(response.sdkResponse.metadata()));
    }

    @Override
    public Publisher<InputStreamBlob> readReactive(BucketName bucketName, BlobId blobId) {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        return getObject(resolvedBucketName, blobId)
            .onErrorMap(NoSuchBucketException.class, e -> new ObjectNotFoundException("Bucket not found " + resolvedBucketName.asString(), e))
            .onErrorMap(NoSuchKeyException.class, e -> new ObjectNotFoundException("Blob not found " + blobId.asString() + " in bucket " + resolvedBucketName.asString(), e))
            .publishOn(ReactorUtils.BLOCKING_CALL_WRAPPER)
            .map(res -> InputStreamBlob.of(ReactorUtils.toInputStream(res.flux), asBlobMetadata(res.sdkResponse.metadata())));
    }

    private static class FluxResponse {
        final CompletableFuture<FluxResponse> supportingCompletableFuture = new CompletableFuture<>();
        GetObjectResponse sdkResponse;
        Flux<ByteBuffer> flux;
    }

    private Mono<FluxResponse> getObject(BucketName bucketName, BlobId blobId) {
        return getObjectFromStore(bucketName, blobId)
            .onErrorResume(e -> e instanceof NoSuchKeyException || e instanceof NoSuchBucketException, e -> {
                if (fallbackNamespace.isPresent() && bucketNameResolver.isNameSpace(bucketName)) {
                    return getObjectFromStore(fallbackNamespace.get(), blobId);
                }
                return Mono.error(e);
            });
    }

    private Mono<FluxResponse> getObjectFromStore(BucketName bucketName, BlobId blobId) {
        return buildGetObjectRequestBuilder(bucketName, blobId)
            .flatMap(getObjectRequestBuilder -> Mono.fromFuture(() ->
                    client.getObject(getObjectRequestBuilder.build(),
                        new AsyncResponseTransformer<GetObjectResponse, FluxResponse>() {

                            FluxResponse response;

                            @Override
                            public CompletableFuture<FluxResponse> prepare() {
                                response = new FluxResponse();
                                return response.supportingCompletableFuture;
                            }

                            @Override
                            public void onResponse(GetObjectResponse response) {
                                this.response.sdkResponse = response;
                            }

                            @Override
                            public void exceptionOccurred(Throwable error) {
                                this.response.supportingCompletableFuture.completeExceptionally(error);
                            }

                            @Override
                            public void onStream(SdkPublisher<ByteBuffer> publisher) {
                                response.flux = Flux.from(publisher);
                                response.supportingCompletableFuture.complete(response);
                            }
                        }))
                .switchIfEmpty(Mono.error(() -> new ObjectStoreIOException("Request was unexpectedly canceled, no GetObjectResponse"))));
    }

    @Override
    public Publisher<BytesBlob> readBytes(BucketName bucketName, BlobId blobId) {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        return getObjectBytes(resolvedBucketName, blobId)
            .onErrorMap(NoSuchBucketException.class, e -> new ObjectNotFoundException("Bucket not found " + resolvedBucketName.asString(), e))
            .onErrorMap(NoSuchKeyException.class, e -> new ObjectNotFoundException("Blob not found " + blobId.asString() + " in bucket " + resolvedBucketName.asString(), e))
            .publishOn(Schedulers.parallel())
            .map(responseBytes -> BytesBlob.of(responseBytes.asByteArrayUnsafe(), asBlobMetadata(responseBytes.response().metadata())))
            .onErrorMap(e -> e.getCause() instanceof OutOfMemoryError, Throwable::getCause);
    }

    @Override
    public Mono<Blob> readRange(BucketName bucketName, BlobId blobId, long start, long end) {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);
        String rangeHeader = formatRangeHeader(start, end);

        return getObjectRangeBytes(resolvedBucketName, blobId, rangeHeader)
            .onErrorMap(NoSuchBucketException.class, e -> new ObjectNotFoundException("Bucket not found " + resolvedBucketName.asString(), e))
            .onErrorMap(NoSuchKeyException.class, e -> new ObjectNotFoundException("Blob not found " + blobId.asString() + " in bucket " + resolvedBucketName.asString(), e))
            .onErrorMap(e -> (e instanceof S3Exception s3 && s3.statusCode() == 416)
                    || (e.getCause() instanceof S3Exception s3Cause && s3Cause.statusCode() == 416),
                e -> new IllegalArgumentException("Range not satisfiable: " + rangeHeader, e))
            .publishOn(Schedulers.parallel())
            .map(responseBytes -> {
                long totalObjectSize = extractTotalObjectSize(responseBytes.response());
                BlobMetadata metadata = asBlobMetadata(responseBytes.response().metadata())
                    .withMetadata(TOTAL_OBJECT_SIZE, new BlobMetadataValue(String.valueOf(totalObjectSize)));
                return (Blob) BytesBlob.of(responseBytes.asByteArrayUnsafe(), metadata);
            })
            .onErrorMap(e -> e.getCause() instanceof OutOfMemoryError, Throwable::getCause);
    }

    private String formatRangeHeader(long start, long end) {
        if (start < 0) {
            return "bytes=" + start;
        }
        if (end < 0) {
            return "bytes=" + start + "-";
        }
        Preconditions.checkArgument(end >= start, "'end' (%s) must be greater than or equal to 'start' (%s)", end, start);
        return "bytes=" + start + "-" + end;
    }

    private long extractTotalObjectSize(GetObjectResponse response) {
        String contentRange = response.contentRange();
        if (contentRange != null && contentRange.contains("/")) {
            String totalPart = contentRange.substring(contentRange.lastIndexOf('/') + 1).trim();
            try {
                return Long.parseLong(totalPart);
            } catch (NumberFormatException e) {
                // fall through
            }
        }
        Long contentLength = response.contentLength();
        return contentLength != null ? contentLength : 0L;
    }

    private Mono<ResponseBytes<GetObjectResponse>> getObjectBytes(BucketName bucketName, BlobId blobId) {
        return getObjectBytesFromStore(bucketName, blobId)
                .onErrorResume(e -> e instanceof NoSuchKeyException || e instanceof NoSuchBucketException, e -> {
                    if (fallbackNamespace.isPresent() && bucketNameResolver.isNameSpace(bucketName)) {
                        return getObjectBytesFromStore(fallbackNamespace.get(), blobId);
                    }
                    return Mono.error(e);
                });
    }

    private Mono<ResponseBytes<GetObjectResponse>> getObjectRangeBytes(BucketName bucketName, BlobId blobId, String rangeHeader) {
        return getObjectRangeBytesFromStore(bucketName, blobId, rangeHeader)
                .onErrorResume(e -> e instanceof NoSuchKeyException || e instanceof NoSuchBucketException, e -> {
                    if (fallbackNamespace.isPresent() && bucketNameResolver.isNameSpace(bucketName)) {
                        return getObjectRangeBytesFromStore(fallbackNamespace.get(), blobId, rangeHeader);
                    }
                    return Mono.error(e);
                });
    }

    private Mono<ResponseBytes<GetObjectResponse>> getObjectBytesFromStore(BucketName bucketName, BlobId blobId) {
        return buildGetObjectRequestBuilder(bucketName, blobId)
            .flatMap(putObjectRequest -> Mono.fromFuture(() ->
                client.getObject(putObjectRequest.build(), new MinimalCopyBytesResponseTransformer(configuration, blobId))));
    }

    private Mono<ResponseBytes<GetObjectResponse>> getObjectRangeBytesFromStore(BucketName bucketName, BlobId blobId, String rangeHeader) {
        return buildGetObjectRequestBuilder(bucketName, blobId)
            .map(builder -> builder.range(rangeHeader))
            .flatMap(putObjectRequest -> Mono.fromFuture(() ->
                client.getObject(putObjectRequest.build(), new MinimalCopyBytesResponseTransformer(configuration, blobId))));
    }

    private Mono<GetObjectRequest.Builder> buildGetObjectRequestBuilder(BucketName bucketName, BlobId blobId) {
        GetObjectRequest.Builder baseBuilder = GetObjectRequest.builder()
            .bucket(bucketName.asString())
            .key(blobId.asString());

        if (s3RequestOption.ssec().enable()) {
            return Mono.from(s3RequestOption.ssec().sseCustomerKeyFactory().get()
                    .generate(bucketName, blobId))
                .map(sseCustomerKey -> baseBuilder
                    .sseCustomerAlgorithm(sseCustomerKey.ssecAlgorithm())
                    .sseCustomerKey(sseCustomerKey.customerKey())
                    .sseCustomerKeyMD5(sseCustomerKey.md5()));
        }

        return Mono.just(baseBuilder);
    }

    @Override
    public Publisher<Void> save(BucketName bucketName, BlobId blobId, Blob blob) {
        return switch (blob) {
            case BytesBlob bytesBlob -> save(bucketName, blobId, bytesBlob.payload(), bytesBlob.metadata());
            case InputStreamBlob inputStreamBlob -> save(bucketName, blobId, inputStreamBlob.payload(), inputStreamBlob.metadata());
            case ByteSourceBlob byteSourceBlob -> save(bucketName, blobId, byteSourceBlob.payload(), byteSourceBlob.metadata());
        };
    }

    private Mono<Void> save(BucketName bucketName, BlobId blobId, byte[] data, BlobMetadata blobMetadata) {
        if (data.length > configuration.getMultipartUploadThreshold()) {
            return save(bucketName, blobId, ByteSource.wrap(data), blobMetadata);
        }

        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        return buildPutObjectRequestBuilder(resolvedBucketName, data.length, blobId, blobMetadata)
            .flatMap(putObjectRequest -> Mono.fromFuture(() ->
                    client.putObject(putObjectRequest.build(), AsyncRequestBody.fromBytes(data)))
                .onErrorResume(this::isAlreadyStored, e -> Mono.empty())
                .retryWhen(createBucketOnRetry(resolvedBucketName))
                .publishOn(Schedulers.parallel()))
            .then();
    }

    private Mono<Void> save(BucketName bucketName, BlobId blobId, InputStream inputStream, BlobMetadata blobMetadata) {
        Preconditions.checkNotNull(inputStream);

        return uploadUsingFile(bucketName, blobId, inputStream, blobMetadata);
    }

    private Mono<Void> uploadUsingFile(BucketName bucketName, BlobId blobId, InputStream inputStream, BlobMetadata blobMetadata) {
        return Mono.using(
            () -> new FileBackedOutputStream(FILE_THRESHOLD),
            fileBackedOutputStream ->
                Mono.fromCallable(() -> IOUtils.copyLarge(inputStream, fileBackedOutputStream))
                    .flatMap(size -> save(bucketName, blobId, new FileBackedOutputStreamByteSource(fileBackedOutputStream, size), blobMetadata)),
            Throwing.consumer(FileBackedOutputStream::reset),
            LAZY)
            .onErrorMap(IOException.class, e -> new ObjectStoreIOException("Error saving blob", e))
            .publishOn(Schedulers.parallel());
    }

    private Mono<Void> save(BucketName bucketName, BlobId blobId, ByteSource content, BlobMetadata metadata) {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        return Mono.fromCallable(content::size)
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap(contentLength ->
                Mono.usingWhen(Mono.fromCallable(content::openStream).subscribeOn(Schedulers.boundedElastic()),
                    stream -> save(resolvedBucketName, blobId, stream, contentLength, metadata),
                    stream -> Mono.fromRunnable(Throwing.runnable(stream::close))))
            .retryWhen(createBucketOnRetry(resolvedBucketName))
            .onErrorMap(IOException.class, e -> new ObjectStoreIOException("Error saving blob", e))
            .retryWhen(configuration.uploadRetrySpec())
            .onErrorMap(SdkClientException.class, e -> new ObjectStoreIOException("Error saving blob", e))
            .then();
    }

    private Mono<Void> save(BucketName resolvedBucketName, BlobId blobId, InputStream stream, long contentLength, BlobMetadata metadata) {
        if (contentLength > configuration.getMultipartUploadThreshold()) {
            return multipartUpload(resolvedBucketName, blobId, stream, contentLength, metadata);
        }
        return putObject(resolvedBucketName, blobId, stream, contentLength, metadata).then();
    }

    private Mono<PutObjectResponse> putObject(BucketName resolvedBucketName, BlobId blobId, InputStream stream, long contentLength, BlobMetadata metadata) {
        int chunkSize = chunkSize(contentLength);

        return buildPutObjectRequestBuilder(resolvedBucketName, contentLength, blobId, metadata)
            .flatMap(putObjectRequest -> Mono.fromFuture(() -> client.putObject(putObjectRequest.build(),
                    AsyncRequestBody.fromPublisher(chunkStream(chunkSize, stream)
                        .subscribeOn(Schedulers.boundedElastic()))))
                .onErrorResume(this::isAlreadyStored, e -> Mono.empty()));
    }

    /**
     * S3 rejects single PUTs larger than 5 GB. Big blobs are thus uploaded as several parts read one after the other
     * from the stream, which bounds memory usage. Failures abort the upload so that the uploaded parts do not linger
     * (and get billed) in the bucket. Retries and bucket creation are handled by the caller, which restarts the whole
     * upload from a fresh stream.
     */
    private Mono<Void> multipartUpload(BucketName resolvedBucketName, BlobId blobId, InputStream stream, long contentLength, BlobMetadata metadata) {
        long partSize = configuration.getMultipartUploadPartSize();
        long partCount = (contentLength + partSize - 1) / partSize;
        if (partCount > MAX_MULTIPART_UPLOAD_PART_COUNT) {
            return Mono.error(new ObjectStoreIOException("Can not upload " + blobId.asString() + " of " + contentLength
                + " bytes: it would need " + partCount + " parts of " + partSize + " bytes while S3 allows at most "
                + MAX_MULTIPART_UPLOAD_PART_COUNT + " parts. Consider increasing the multipart upload part size."));
        }

        return sseCustomerKey(resolvedBucketName, blobId)
            .flatMap(sseCustomerKey -> Mono.usingWhen(
                createMultipartUpload(resolvedBucketName, blobId, metadata, sseCustomerKey),
                uploadId -> Flux.range(1, (int) partCount)
                    .concatMap(partNumber -> uploadPart(resolvedBucketName, blobId, uploadId, partNumber,
                        Math.min(partSize, contentLength - (partNumber - 1) * partSize), stream, sseCustomerKey))
                    .collect(ImmutableList.toImmutableList())
                    .flatMap(parts -> completeMultipartUpload(resolvedBucketName, blobId, uploadId, parts, sseCustomerKey)),
                uploadId -> Mono.empty(),
                (uploadId, error) -> abortMultipartUpload(resolvedBucketName, blobId, uploadId),
                uploadId -> abortMultipartUpload(resolvedBucketName, blobId, uploadId)))
            .onErrorResume(this::isAlreadyStored, e -> Mono.empty());
    }

    private Mono<java.util.Optional<SSECustomerKey>> sseCustomerKey(BucketName bucketName, BlobId blobId) {
        if (s3RequestOption.ssec().enable()) {
            return Mono.from(s3RequestOption.ssec().sseCustomerKeyFactory().get().generate(bucketName, blobId))
                .map(java.util.Optional::of);
        }
        return Mono.just(java.util.Optional.empty());
    }

    private Mono<String> createMultipartUpload(BucketName bucketName, BlobId blobId, BlobMetadata metadata, java.util.Optional<SSECustomerKey> sseCustomerKey) {
        CreateMultipartUploadRequest.Builder builder = CreateMultipartUploadRequest.builder()
            .bucket(bucketName.asString())
            .key(blobId.asString())
            .metadata(asS3Metadata(metadata));
        sseCustomerKey.ifPresent(key -> builder
            .sseCustomerAlgorithm(key.ssecAlgorithm())
            .sseCustomerKey(key.customerKey())
            .sseCustomerKeyMD5(key.md5()));

        return Mono.fromFuture(() -> client.createMultipartUpload(builder.build()))
            .map(CreateMultipartUploadResponse::uploadId);
    }

    private Mono<CompletedPart> uploadPart(BucketName bucketName, BlobId blobId, String uploadId, int partNumber, long partLength,
                                           InputStream stream, java.util.Optional<SSECustomerKey> sseCustomerKey) {
        UploadPartRequest.Builder builder = UploadPartRequest.builder()
            .bucket(bucketName.asString())
            .key(blobId.asString())
            .uploadId(uploadId)
            .partNumber(partNumber)
            .contentLength(partLength);
        sseCustomerKey.ifPresent(key -> builder
            .sseCustomerAlgorithm(key.ssecAlgorithm())
            .sseCustomerKey(key.customerKey())
            .sseCustomerKeyMD5(key.md5()));

        return Mono.fromFuture(() -> client.uploadPart(builder.build(),
                AsyncRequestBody.fromPublisher(chunkStream(chunkSize(partLength), ByteStreams.limit(stream, partLength))
                    .subscribeOn(Schedulers.boundedElastic()))))
            .map(response -> CompletedPart.builder()
                .partNumber(partNumber)
                .eTag(response.eTag())
                .build());
    }

    private Mono<Void> completeMultipartUpload(BucketName bucketName, BlobId blobId, String uploadId, List<CompletedPart> parts,
                                               java.util.Optional<SSECustomerKey> sseCustomerKey) {
        CompleteMultipartUploadRequest.Builder builder = CompleteMultipartUploadRequest.builder()
            .bucket(bucketName.asString())
            .key(blobId.asString())
            .uploadId(uploadId)
            .multipartUpload(upload -> upload.parts(parts));
        if (s3RequestOption.ifNoneMatch()) {
            builder.ifNoneMatch(ANY_ETAG);
        }
        sseCustomerKey.ifPresent(key -> builder
            .sseCustomerAlgorithm(key.ssecAlgorithm())
            .sseCustomerKey(key.customerKey())
            .sseCustomerKeyMD5(key.md5()));

        return Mono.fromFuture(() -> client.completeMultipartUpload(builder.build()))
            .then();
    }

    private Mono<Void> abortMultipartUpload(BucketName bucketName, BlobId blobId, String uploadId) {
        return Mono.fromFuture(() -> client.abortMultipartUpload(builder -> builder
                .bucket(bucketName.asString())
                .key(blobId.asString())
                .uploadId(uploadId)))
            .onErrorResume(e -> {
                LOGGER.warn("Failed to abort multipart upload {} of {} in bucket {}", uploadId, blobId.asString(), bucketName.asString(), e);
                return Mono.empty();
            })
            .then();
    }

    @VisibleForTesting
    static int chunkSize(long contentLength) {
        // Compute the minimum on longs: casting first overflows for contents larger than Integer.MAX_VALUE
        return (int) Math.min(contentLength, CHUNK_SIZE);
    }

    private Mono<PutObjectRequest.Builder> buildPutObjectRequestBuilder(BucketName bucketName, long contentLength, BlobId blobId, BlobMetadata blobMetadata) {
        PutObjectRequest.Builder baseBuilder = PutObjectRequest.builder()
            .bucket(bucketName.asString())
            .key(blobId.asString())
            .contentLength(contentLength)
            .metadata(asS3Metadata(blobMetadata));

        if (s3RequestOption.ifNoneMatch()) {
            baseBuilder.ifNoneMatch(ANY_ETAG);
        }

        if (s3RequestOption.ssec().enable()) {
            return Mono.from(s3RequestOption.ssec().sseCustomerKeyFactory().get().generate(bucketName, blobId))
                .map(sseCustomerKey -> baseBuilder
                    .sseCustomerAlgorithm(sseCustomerKey.ssecAlgorithm())
                    .sseCustomerKey(sseCustomerKey.customerKey())
                    .sseCustomerKeyMD5(sseCustomerKey.md5()));
        }

        return Mono.just(baseBuilder);
    }

    /**
     * `If-None-Match: *` is the only precondition this DAO ever sets, and it only sets it upon upload when conditional
     * writes are enabled. A `412 PreconditionFailed` answer to such an upload thus means one thing only: the object is
     * already stored. As blob ids are content addressed it already holds the very same content, hence the write is a
     * no-op rather than a failure.
     *
     * Both the flag and the error code are part of the check: absent the `If-None-Match` header no precondition can
     * have failed, and a `412` would then denote something we do not understand, which must be reported.
     */
    private boolean isAlreadyStored(Throwable throwable) {
        return s3RequestOption.ifNoneMatch()
            && Throwables.getCausalChain(throwable)
                .stream()
                .anyMatch(S3BlobStoreDAO::isPreconditionFailed);
    }

    private boolean isConditionalRequestConflict(Throwable throwable) {
        return s3RequestOption.ifNoneMatch()
            && Throwables.getCausalChain(throwable)
                .stream()
                .anyMatch(S3BlobStoreDAO::isConditionalRequestConflictResponse);
    }

    private Map<String, String> asS3Metadata(BlobMetadata metadata) {
        return metadata.underlyingMap()
            .entrySet()
            .stream()
            .collect(ImmutableMap.toImmutableMap(entry -> entry.getKey().name(), entry -> entry.getValue().value()));
    }

    private BlobMetadata asBlobMetadata(Map<String, String> metadata) {
        return new BlobMetadata(metadata.entrySet()
            .stream()
            .collect(ImmutableMap.toImmutableMap(
                entry -> new BlobMetadataName(entry.getKey()),
                entry -> new BlobMetadataValue(entry.getValue()))));
    }

    private Flux<ByteBuffer> chunkStream(int chunkSize, InputStream stream) {
        if (chunkSize == 0) {
            return Flux.empty();
        }
        return ReactorUtils.toChunks(stream, chunkSize)
            .subscribeOn(Schedulers.boundedElastic());
    }

    private RetryBackoffSpec createBucketOnRetry(BucketName bucketName) {
        return RetryBackoffSpec.backoff(MAX_RETRIES, FIRST_BACK_OFF)
            .maxAttempts(MAX_RETRIES)
            .doBeforeRetryAsync(retrySignal -> {
                if (retrySignal.failure() instanceof NoSuchBucketException) {
                    return Mono.fromFuture(client.createBucket(builder -> builder.bucket(bucketName.asString())))
                        .onErrorResume(BucketAlreadyOwnedByYouException.class, e -> Mono.empty())
                        .then();
                } else if (isConditionalRequestConflict(retrySignal.failure())) {
                    // Completing this hook lets retryWhen retry, as AWS recommends for PutObject 409 responses:
                    // https://docs.aws.amazon.com/AmazonS3/latest/API/API_PutObject.html
                    return Mono.empty();
                } else {
                    return Mono.error(retrySignal.failure());
                }
            });
    }

    @Override
    public Mono<Void> delete(BucketName bucketName, BlobId blobId) {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        return Mono.fromFuture(() ->
                client.deleteObject(delete -> delete.bucket(resolvedBucketName.asString()).key(blobId.asString())))
            .then()
            .onErrorResume(NoSuchBucketException.class, e -> Mono.empty())
            .publishOn(Schedulers.parallel());
    }

    @Override
    public Publisher<Void> delete(BucketName bucketName, Collection<BlobId> blobIds) {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        return deleteObjects(resolvedBucketName,
            blobIds.stream()
                .map(BlobId::asString)
                .map(id -> ObjectIdentifier.builder().key(id).build())
                .collect(ImmutableList.toImmutableList()))
            .then()
            .onErrorResume(NoSuchBucketException.class, e -> Mono.empty());
    }

    @Override
    public Mono<Void> deleteBucket(BucketName bucketName) {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        return deleteResolvedBucket(resolvedBucketName);
    }

    private Mono<Void> deleteResolvedBucket(BucketName bucketName) {
        return emptyBucket(bucketName)
            .onErrorResume(throwable -> throwable instanceof CompletionException && throwable.getCause() instanceof NoSuchBucketException, t -> Mono.just(bucketName))
            .flatMap(ignore -> Mono.fromFuture(() ->
                client.deleteBucket(builder -> builder.bucket(bucketName.asString()))))
            .onErrorResume(NoSuchBucketException.class, t -> Mono.empty())
            .then()
            .publishOn(Schedulers.parallel());
    }

    private Mono<BucketName> emptyBucket(BucketName bucketName) {
        return Flux.from(client.listObjectsV2Paginator(builder -> builder.bucket(bucketName.asString())))
            .flatMap(response -> Flux.fromIterable(response.contents())
                .window(EMPTY_BUCKET_BATCH_SIZE)
                .flatMap(this::buildListForBatch, DEFAULT_CONCURRENCY)
                .flatMap(identifiers -> deleteObjects(bucketName, identifiers), DEFAULT_CONCURRENCY)
                .then(Mono.just(response)))
            .then(Mono.just(bucketName));
    }

    private Mono<List<ObjectIdentifier>> buildListForBatch(Flux<S3Object> batch) {
        return batch
            .map(element -> ObjectIdentifier.builder().key(element.key()).build())
            .collect(ImmutableList.toImmutableList());
    }

    private Mono<DeleteObjectsResponse> deleteObjects(BucketName bucketName, List<ObjectIdentifier> identifiers) {
        return Mono.fromFuture(() -> client.deleteObjects(builder ->
            builder.bucket(bucketName.asString()).delete(delete -> delete.objects(identifiers))));
    }

    @VisibleForTesting
    public Mono<Void> deleteAllBuckets() {
        return Mono.fromFuture(client::listBuckets)
            .publishOn(Schedulers.parallel())
            .flatMapIterable(ListBucketsResponse::buckets)
                .flatMap(bucket -> deleteResolvedBucket(BucketName.of(bucket.name())), DEFAULT_CONCURRENCY)
            .then();
    }

    @Override
    public Publisher<BucketName> listBuckets() {
        return Mono.fromFuture(client::listBuckets)
            .flatMapIterable(ListBucketsResponse::buckets)
            .map(Bucket::name)
            .handle((bucket, sink) -> bucketNameResolver.unresolve(BucketName.of(bucket))
                .ifPresent(sink::next));
    }

    @Override
    public Publisher<BlobId> listBlobs(BucketName bucketName) {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        return listBlobs(builder -> builder.bucket(resolvedBucketName.asString()));
    }

    @Override
    public Publisher<BlobId> listBlobs(BucketName bucketName, String prefix) {
        BucketName resolvedBucketName = bucketNameResolver.resolve(bucketName);

        return listBlobs(builder -> builder.bucket(resolvedBucketName.asString()).prefix(prefix));
    }

    private Publisher<BlobId> listBlobs(Consumer<ListObjectsV2Request.Builder> request) {
        return Flux.from(client.listObjectsV2Paginator(request))
            .flatMapIterable(ListObjectsV2Response::contents)
            .map(S3Object::key)
            .map(blobIdFactory::parse)
            .onErrorResume(e -> e.getCause() instanceof NoSuchBucketException, e -> Flux.empty())
            .onErrorResume(NoSuchBucketException.class, e -> Flux.empty());
    }
}
