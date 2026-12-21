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

package org.apache.james.webadmin.integration.postgres;

import static io.restassured.RestAssured.given;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.apache.james.data.UsersRepositoryModuleChooser.Implementation.DEFAULT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.inject.Inject;
import jakarta.mail.Flags;

import org.apache.james.GuiceJamesServer;
import org.apache.james.GuiceModuleTestExtension;
import org.apache.james.JamesServerBuilder;
import org.apache.james.JamesServerExtension;
import org.apache.james.PostgresJamesConfiguration;
import org.apache.james.PostgresJamesServerMain;
import org.apache.james.SearchConfiguration;
import org.apache.james.backends.postgres.PostgresExtension;
import org.apache.james.blob.api.BlobId;
import org.apache.james.blob.api.BlobStore;
import org.apache.james.blob.api.BlobStoreDAO;
import org.apache.james.blob.api.ChunkMarker;
import org.apache.james.blob.compaction.CompactionConfiguration;
import org.apache.james.core.Username;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageUid;
import org.apache.james.mailbox.model.FetchGroup;
import org.apache.james.mailbox.model.MailboxConstants;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.modules.AwsS3BlobStoreExtension;
import org.apache.james.modules.MailboxProbeImpl;
import org.apache.james.modules.TestJMAPServerModule;
import org.apache.james.modules.blobstore.BlobStoreConfiguration;
import org.apache.james.probe.DataProbe;
import org.apache.james.server.blob.deduplication.GenerationAwareBlobId;
import org.apache.james.utils.DataProbeImpl;
import org.apache.james.utils.GuiceProbe;
import org.apache.james.utils.UpdatableTickingClock;
import org.apache.james.utils.WebAdminGuiceProbe;
import org.apache.james.vault.VaultConfiguration;
import org.apache.james.webadmin.WebAdminUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.google.common.collect.Sets;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;

import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class PostgresWebAdminServerBlobCompactionIntegrationTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Username USER = Username.of("username@domain.test");
    private static final MailboxPath INBOX = MailboxPath.inbox(USER);
    private static final int MAX_PACKABLE_SIZE = 512;
    // Fit all small blobs in one chunk. A final window of one would leave a referenced standalone blob.
    private static final CompactionConfiguration COMPACTION = new CompactionConfiguration(32 * 1024, MAX_PACKABLE_SIZE,
        0.5, 1600, 128, 1e-6, 2);

    @RegisterExtension
    static JamesServerExtension server = new JamesServerBuilder<PostgresJamesConfiguration>(tmpDir ->
        PostgresJamesConfiguration.builder()
            .workingDirectory(tmpDir)
            .configurationFromClasspath()
            .searchConfiguration(SearchConfiguration.scanning())
            .usersRepository(DEFAULT)
            .eventBusImpl(PostgresJamesConfiguration.EventBusImpl.IN_MEMORY)
            .deletedMessageVaultConfiguration(VaultConfiguration.DEFAULT)
            .blobStore(BlobStoreConfiguration.s3().disableCache().deduplication().noCryptoConfig().compactionConfig(COMPACTION))
            .build())
        .extension(PostgresExtension.empty())
        .extension(new AwsS3BlobStoreExtension())
        .extension(new GuiceModuleTestExtension() {
            @Override
            public Module getModule() {
                return binder -> {
                    binder.bind(Clock.class).toInstance(new UpdatableTickingClock(START));
                    Multibinder.newSetBinder(binder, GuiceProbe.class).addBinding().to(CompactionProbe.class);
                };
            }
        })
        .server(configuration -> PostgresJamesServerMain.createServer(configuration).overrideWith(new TestJMAPServerModule()))
        .build();

    public static class CompactionProbe implements GuiceProbe {
        private final MailboxManager mailboxManager;
        private final BlobStore blobStore;
        private final BlobStoreDAO dao;
        private final Clock clock;
        private final GenerationAwareBlobId.Configuration generations;

        @Inject
        CompactionProbe(MailboxManager mailboxManager, BlobStore blobStore, BlobStoreDAO dao, Clock clock,
                        GenerationAwareBlobId.Configuration generations) {
            this.mailboxManager = mailboxManager;
            this.blobStore = blobStore;
            this.dao = dao;
            this.clock = clock;
            this.generations = generations;
        }

        Set<BlobId> objects() {
            return Flux.from(dao.listBlobs(blobStore.getDefaultBucketName())).collect(Collectors.toSet()).block();
        }

        int blobSize(BlobId id) {
            return Mono.from(dao.readBytes(blobStore.getDefaultBucketName(), id)).block().payload().length;
        }

        byte[] read(MessageUid uid) throws Exception {
            MailboxSession session = mailboxManager.createSystemSession(USER);
            try (InputStream content = mailboxManager.getMailbox(INBOX, session)
                .getMessages(MessageRange.one(uid), FetchGroup.FULL_CONTENT, session).next().getFullContent().getInputStream()) {
                return content.readAllBytes();
            }
        }

        long generation() {
            return START.getEpochSecond() / generations.getDuration().toSeconds();
        }

        void ageGeneration() {
            ((UpdatableTickingClock) clock).setInstant(START.plus(generations.getDuration().multipliedBy(2)));
        }
    }

    private record Mail(MessageUid uid, byte[] bytes) {
    }

    private MailboxProbeImpl mailbox;
    private CompactionProbe probe;

    @BeforeEach
    void setUp(GuiceJamesServer james) throws Exception {
        DataProbe data = james.getProbe(DataProbeImpl.class);
        data.addDomain(USER.getDomainPart().orElseThrow().asString());
        data.addUser(USER.asString(), "secret");
        mailbox = james.getProbe(MailboxProbeImpl.class);
        mailbox.createMailbox(MailboxConstants.USER_NAMESPACE, USER.asString(), MailboxConstants.INBOX);
        probe = james.getProbe(CompactionProbe.class);
        RestAssured.requestSpecification = WebAdminUtils.buildRequestSpecification(james.getProbe(WebAdminGuiceProbe.class).getWebAdminPort()).build();
        RestAssured.enableLoggingOfRequestAndResponseIfValidationFails();
    }

    @Test
    void shouldCompactCollectAndRecompactWithoutChangingMail() throws Exception {
        List<Mail> smallMails = new ArrayList<>();
        for (int index = 0; index < 20; index++) {
            smallMails.add(append(index, 280));
        }
        Set<BlobId> originals = probe.objects();
        Mail large = append(20, 1200);
        Set<BlobId> oversizedBodies = Sets.difference(probe.objects(), originals).stream()
            .filter(id -> probe.blobSize(id) > MAX_PACKABLE_SIZE)
            .collect(Collectors.toSet());
        assertThat(oversizedBodies).hasSize(1);
        probe.ageGeneration();

        compact("initial-compaction").body("additionalInformation.chunksWritten", is(1));
        assertAllReadable(smallMails);
        assertAllReadable(List.of(large));

        Set<BlobId> chunks = probe.objects().stream().filter(ChunkMarker::isChunkId).collect(Collectors.toSet());
        assertThat(chunks).isNotEmpty();
        String gcId = given().queryParam("scope", "unreferenced").delete("/blobs")
            .then().statusCode(201).extract().path("taskId");
        await(gcId).body("additionalInformation.gcedBlobCount", greaterThan(0));
        assertThat(probe.objects()).containsAll(chunks).containsAll(oversizedBodies)
            .doesNotContainAnyElementsOf(originals);
        assertAllReadable(smallMails);
        assertAllReadable(List.of(large));

        mailbox.deleteMessage(smallMails.subList(2, smallMails.size()).stream().map(Mail::uid).toList(), INBOX, USER);
        compact("re-compaction");
        compact("re-compaction").body("additionalInformation.deletedChunks", greaterThan(0));
        assertAllReadable(smallMails.subList(0, 2));
        assertAllReadable(List.of(large));
    }

    @Test
    void shouldRejectActiveGeneration() {
        given().queryParam("action", "initial-compaction").queryParam("generation", probe.generation())
            .post("/blobs").then().statusCode(400);
    }

    private Mail append(int index, int bodySize) throws Exception {
        byte[] bytes = ("From: sender@domain.test\r\nTo: username@domain.test\r\nSubject: test " + index
            + "\r\n\r\n" + index + " " + "x".repeat(bodySize) + "\r\n").getBytes(US_ASCII);
        MessageUid uid = mailbox.appendMessage(USER.asString(), INBOX, new ByteArrayInputStream(bytes),
            Date.from(START), false, new Flags()).getUid();
        return new Mail(uid, bytes);
    }

    private void assertAllReadable(List<Mail> mails) throws Exception {
        for (Mail mail : mails) {
            assertThat(probe.read(mail.uid())).containsExactly(mail.bytes());
        }
    }

    private ValidatableResponse compact(String action) {
        String id = given().queryParam("action", action).queryParam("generation", probe.generation())
            .post("/blobs").then().statusCode(201).extract().path("taskId");
        return await(id).body("additionalInformation.failedReferenceUpdates", is(0));
    }

    private ValidatableResponse await(String taskId) {
        return given().get("/tasks/" + taskId + "/await").then().statusCode(200).body("status", is("completed"));
    }
}
