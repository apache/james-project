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

package org.apache.james.blob.postgres;

import static org.apache.james.blob.postgres.PostgresBlobStorageDataDefinition.PostgresBlobStorageTable.BLOB_ID;
import static org.apache.james.blob.postgres.PostgresBlobStorageDataDefinition.PostgresBlobStorageTable.BUCKET_NAME;
import static org.apache.james.blob.postgres.PostgresBlobStorageDataDefinition.PostgresBlobStorageTable.DATA;
import static org.apache.james.blob.postgres.PostgresBlobStorageDataDefinition.PostgresBlobStorageTable.METADATA;
import static org.apache.james.blob.postgres.PostgresBlobStorageDataDefinition.PostgresBlobStorageTable.SIZE;
import static org.apache.james.blob.postgres.PostgresBlobStorageDataDefinition.PostgresBlobStorageTable.TABLE_NAME;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;

import jakarta.inject.Inject;

import org.apache.commons.io.IOUtils;
import org.apache.james.backends.postgres.utils.PostgresExecutor;
import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.BucketName;
import org.apache.james.blob.api.ObjectNotFoundException;
import org.apache.james.blob.api.ObjectStoreIOException;
import org.jooq.Condition;
import org.jooq.Record1;
import org.jooq.impl.DSL;
import org.jooq.postgres.extensions.types.Hstore;
import org.reactivestreams.Publisher;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.io.ByteSource;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class PostgresBlobStoreDAO implements BlobStoreDAO {
    private final PostgresExecutor postgresExecutor;
    private final BlobId.Factory blobIdFactory;

    /**
     * Postgres R2DBC driver exchanges a bytea as a single hexadecimal text, twice the size of the data, held in direct memory:
     * larger blobs are exchanged by chunks so that this stays bounded.
     */
    @VisibleForTesting
    static final int CHUNK_SIZE = 2 * 1024 * 1024;

    @Inject
    public PostgresBlobStoreDAO(PostgresExecutor postgresExecutor, BlobId.Factory blobIdFactory) {
        this.postgresExecutor = postgresExecutor;
        this.blobIdFactory = blobIdFactory;
    }

    @Override
    public InputStreamBlob read(BucketName bucketName, BlobId blobId) throws ObjectStoreIOException, ObjectNotFoundException {
        return Mono.from(readReactive(bucketName, blobId))
            .block();
    }

    @Override
    public Mono<InputStreamBlob> readReactive(BucketName bucketName, BlobId blobId) {
        return Mono.from(readBytes(bucketName, blobId))
            .map(BytesBlob::asInputStream);
    }

    @Override
    public Publisher<BytesBlob> readBytes(BucketName bucketName, BlobId blobId) {
        return postgresExecutor.executeRow(dsl -> Mono.from(dsl.select(SIZE, METADATA, DSL.when(SIZE.le(CHUNK_SIZE), DATA).as(DATA))
                .from(TABLE_NAME)
                .where(BUCKET_NAME.eq(bucketName.asString()))
                .and(BLOB_ID.eq(blobId.asString()))))
            .switchIfEmpty(Mono.error(() -> new ObjectNotFoundException("Blob " + blobId + " does not exist in bucket " + bucketName)))
            .flatMap(record -> {
                if (record.get(SIZE) > CHUNK_SIZE) {
                    return readByChunks(bucketName, blobId);
                }
                return Mono.just(BytesBlob.of(record.get(DATA), asBlobMetadata(record.get(METADATA))));
            });
    }

    /**
     * All the chunks need to come from the same version of the blob, hence the transaction: a blob can be replaced while being
     * read, and by other bytes when encryption is enabled, as encrypting the same content twice gives different results.
     */
    private Mono<BytesBlob> readByChunks(BucketName bucketName, BlobId blobId) {
        Condition isBlob = BUCKET_NAME.eq(bucketName.asString()).and(BLOB_ID.eq(blobId.asString()));

        return postgresExecutor.executeTransaction(dsl ->
            Mono.from(dsl.query("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"))
                .then(Mono.from(dsl.select(SIZE, METADATA).from(TABLE_NAME).where(isBlob)))
                .switchIfEmpty(Mono.error(() -> new ObjectNotFoundException("Blob " + blobId + " does not exist in bucket " + bucketName)))
                .flatMap(record -> {
                    byte[] data = new byte[record.get(SIZE)];
                    return Flux.range(0, chunkCount(data.length))
                        .concatMap(i -> Mono.from(dsl.select(DSL.field("substring({0} from {1} for {2})", DATA.getDataType(),
                                    DATA, DSL.inline(i * CHUNK_SIZE + 1), DSL.inline(CHUNK_SIZE)))
                                .from(TABLE_NAME)
                                .where(isBlob))
                            .doOnNext(chunk -> System.arraycopy(chunk.value1(), 0, data, i * CHUNK_SIZE, chunk.value1().length)), 1)
                        .then(Mono.fromCallable(() -> BytesBlob.of(data, asBlobMetadata(record.get(METADATA)))));
                }));
    }

    private static int chunkCount(int size) {
        return Math.ceilDiv(size, CHUNK_SIZE);
    }

    @Override
    public Publisher<Void> save(BucketName bucketName, BlobId blobId, Blob blob) {
        return switch (blob) {
            case BytesBlob bytesBlob -> save(bucketName, blobId, bytesBlob.payload(), bytesBlob.metadata());
            case InputStreamBlob inputStreamBlob -> save(bucketName, blobId, inputStreamBlob.payload(), inputStreamBlob.metadata());
            case ByteSourceBlob byteSourceBlob -> save(bucketName, blobId, byteSourceBlob.payload(), byteSourceBlob.metadata());
        };
    }

    private Mono<Void> save(BucketName bucketName, BlobId blobId, byte[] data, BlobMetadata metadata) {
        Preconditions.checkNotNull(data);

        if (data.length > CHUNK_SIZE) {
            return saveByChunks(bucketName, blobId, data, metadata);
        }

        return postgresExecutor.executeVoid(dslContext ->
            Mono.from(dslContext.insertInto(TABLE_NAME, BUCKET_NAME, BLOB_ID, DATA, SIZE, METADATA)
                .values(bucketName.asString(),
                    blobId.asString(),
                    data,
                    data.length,
                    asHstore(metadata))
                .onConflict(BUCKET_NAME, BLOB_ID)
                .doUpdate()
                .set(DATA, data)
                .set(SIZE, data.length)
                .set(METADATA, asHstore(metadata))));
    }

    /**
     * Gathers the chunks in a Postgres large object, then copies it into the blob table: all within a transaction, so
     * that neither a partial blob nor the large object can ever be seen.
     */
    private Mono<Void> saveByChunks(BucketName bucketName, BlobId blobId, byte[] data, BlobMetadata metadata) {
        return postgresExecutor.executeTransaction(dsl ->
                Mono.from(dsl.select(DSL.field("lo_create(0)::bigint", Long.class)))
                    .map(Record1::value1)
                    .flatMap(oid -> Flux.range(0, chunkCount(data.length))
                        .concatMap(i -> Mono.from(dsl.selectOne().from("lo_put({0}::oid, {1}::bigint, {2})", DSL.val(oid), DSL.val((long) i * CHUNK_SIZE),
                            DSL.val(Arrays.copyOfRange(data, i * CHUNK_SIZE, Math.min(data.length, (i + 1) * CHUNK_SIZE))))), 1)
                        .then(Mono.from(dsl.insertInto(TABLE_NAME, BUCKET_NAME, BLOB_ID, DATA, SIZE, METADATA)
                            .select(dsl.select(DSL.val(bucketName.asString()), DSL.val(blobId.asString()),
                                DSL.field("lo_get({0}::oid)", DATA.getDataType(), DSL.val(oid)), DSL.val(data.length), DSL.val(asHstore(metadata), METADATA)))
                            .onConflict(BUCKET_NAME, BLOB_ID)
                            .doUpdate()
                            .set(DATA, DSL.excluded(DATA))
                            .set(SIZE, DSL.excluded(SIZE))
                            .set(METADATA, DSL.excluded(METADATA))))
                        .then(Mono.from(dsl.select(DSL.field("lo_unlink({0}::oid)", Integer.class, DSL.val(oid)))))))
            .then();
    }

    private Mono<Void> save(BucketName bucketName, BlobId blobId, InputStream inputStream, BlobMetadata metadata) {
        Preconditions.checkNotNull(inputStream);

        return Mono.fromCallable(() -> {
            try {
                return IOUtils.toByteArray(inputStream);
            } catch (IOException e) {
                throw new ObjectStoreIOException("IOException occurred", e);
            }
        }).flatMap(bytes -> save(bucketName, blobId, bytes, metadata));
    }

    private Mono<Void> save(BucketName bucketName, BlobId blobId, ByteSource content, BlobMetadata metadata) {
        return Mono.fromCallable(() -> {
            try {
                return content.read();
            } catch (IOException e) {
                throw new ObjectStoreIOException("IOException occurred", e);
            }
        }).flatMap(bytes -> save(bucketName, blobId, bytes, metadata));
    }

    @Override
    public Mono<Void> delete(BucketName bucketName, BlobId blobId) {
        return postgresExecutor.executeVoid(dsl -> Mono.from(dsl.deleteFrom(TABLE_NAME)
            .where(BUCKET_NAME.eq(bucketName.asString()))
            .and(BLOB_ID.eq(blobId.asString()))));
    }

    @Override
    public Mono<Void> delete(BucketName bucketName, Collection<BlobId> blobIds) {
        if (blobIds.isEmpty()) {
            return Mono.empty();
        }
        return postgresExecutor.executeVoid(dsl -> Mono.from(dsl.deleteFrom(TABLE_NAME)
            .where(BUCKET_NAME.eq(bucketName.asString()))
            .and(BLOB_ID.in(blobIds.stream().map(BlobId::asString).collect(ImmutableList.toImmutableList())))));
    }

    @Override
    public Mono<Void> deleteBucket(BucketName bucketName) {
        return postgresExecutor.executeVoid(dsl -> Mono.from(dsl.deleteFrom(TABLE_NAME)
            .where(BUCKET_NAME.eq(bucketName.asString()))));
    }

    @Override
    public Flux<BucketName> listBuckets() {
        return postgresExecutor.executeRows(dsl -> Flux.from(dsl.selectDistinct(BUCKET_NAME)
                .from(TABLE_NAME)))
            .map(record -> BucketName.of(record.get(BUCKET_NAME)));
    }

    @Override
    public Flux<BlobId> listBlobs(BucketName bucketName) {
        return postgresExecutor.executeRowsPaginated((dsl, lastRecord) -> dsl.select(BLOB_ID)
                .from(TABLE_NAME)
                .where(BUCKET_NAME.eq(bucketName.asString()))
                .and(lastRecord.map(record -> BLOB_ID.greaterThan(record.get(BLOB_ID))).orElseGet(DSL::noCondition))
                .orderBy(BLOB_ID.asc()))
            .map(record -> blobIdFactory.parse(record.get(BLOB_ID)));
    }

    private Hstore asHstore(BlobMetadata metadata) {
        return Hstore.hstore(metadata.underlyingMap().entrySet().stream()
            .collect(ImmutableMap.toImmutableMap(
                entry -> entry.getKey().name(),
                entry -> entry.getValue().value())));
    }

    private BlobMetadata asBlobMetadata(Hstore hstore) {
        return new BlobMetadata(Optional.ofNullable(hstore)
            .map(Hstore::data)
            .orElseGet(Map::of)
            .entrySet().stream()
            .collect(ImmutableMap.toImmutableMap(
                entry -> new BlobMetadataName(entry.getKey()),
                entry -> new BlobMetadataValue(entry.getValue()))));
    }
}
