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

package org.apache.james.lmtpserver;

import static org.apache.james.jmap.JMAPTestingConstants.DOMAIN;
import static org.apache.james.jmap.JMAPTestingConstants.LOCALHOST_IP;
import static org.apache.mailet.DsnParameters.Notify.DELAY;
import static org.apache.mailet.DsnParameters.Notify.FAILURE;
import static org.apache.mailet.DsnParameters.Notify.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import jakarta.mail.MessagingException;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.commons.io.IOUtils;
import org.apache.james.UserEntityValidator;
import org.apache.james.core.Domain;
import org.apache.james.core.MailAddress;
import org.apache.james.core.Username;
import org.apache.james.core.quota.QuotaCountLimit;
import org.apache.james.core.quota.QuotaCountUsage;
import org.apache.james.dnsservice.api.DNSService;
import org.apache.james.dnsservice.api.InMemoryDNSService;
import org.apache.james.domainlist.api.DomainList;
import org.apache.james.domainlist.lib.DomainListConfiguration;
import org.apache.james.domainlist.memory.MemoryDomainList;
import org.apache.james.filesystem.api.FileSystem;
import org.apache.james.lmtpserver.netty.LMTPServerFactory;
import org.apache.james.mailbox.MailboxManager;
import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.exception.OverQuotaException;
import org.apache.james.mailbox.inmemory.InMemoryMailboxManager;
import org.apache.james.mailbox.inmemory.manager.InMemoryIntegrationResources;
import org.apache.james.mailbox.model.FetchGroup;
import org.apache.james.mailbox.model.MailboxPath;
import org.apache.james.mailbox.model.MessageRange;
import org.apache.james.mailetcontainer.api.MailProcessor;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.protocols.lib.LegacyJavaEncryptionFactory;
import org.apache.james.protocols.lib.mock.ConfigLoader;
import org.apache.james.protocols.lib.mock.MockProtocolHandlerLoader;
import org.apache.james.rrt.api.AliasReverseResolver;
import org.apache.james.rrt.api.CanSendFrom;
import org.apache.james.rrt.api.RecipientRewriteTable;
import org.apache.james.rrt.api.RecipientRewriteTableConfiguration;
import org.apache.james.rrt.lib.AliasReverseResolverImpl;
import org.apache.james.rrt.lib.CanSendFromImpl;
import org.apache.james.rrt.memory.MemoryRecipientRewriteTable;
import org.apache.james.server.core.filesystem.FileSystemImpl;
import org.apache.james.user.api.UsersRepository;
import org.apache.james.user.memory.MemoryUsersRepository;
import org.apache.mailet.DsnParameters;
import org.apache.mailet.Mail;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.fge.lambdas.Throwing;
import com.google.inject.name.Names;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class LmtpServerTest {
    static class RecordingMailProcessor implements MailProcessor {
        private final ArrayList<Mail> mails = new ArrayList<>();
        // The content of the mails is disposed once processed
        private final List<String> receivedHeaders = new CopyOnWriteArrayList<>();

        @Override
        public void service(Mail mail) throws MessagingException {
            mails.add(mail);
            receivedHeaders.add(mail.getMessage().getHeader("Received")[0]);
        }

        public List<Mail> getMails() {
            return mails;
        }
    }

    static class ThrowingMailProcessor implements MailProcessor {
        @Override
        public void service(Mail mail) {
            throw new RuntimeException("Oups");
        }
    }

    static int getLmtpPort(LMTPServerFactory lmtpServerFactory) {
        return lmtpServerFactory.getServers().stream()
            .findFirst()
            .flatMap(server -> server.getListenAddresses().stream().findFirst())
            .map(InetSocketAddress::getPort)
            .orElseThrow(() -> new IllegalStateException("LMTP server not defined"));
    }

    private MemoryDomainList domainList;
    private MemoryUsersRepository usersRepository;
    private InMemoryDNSService dnsService;
    private FileSystem fileSystem;
    private LMTPServerFactory lmtpServerFactory;

    @BeforeEach
    void setUpTestEnvironment() throws Exception {
        dnsService = new InMemoryDNSService()
            .registerMxRecord(Domain.LOCALHOST.asString(), "127.0.0.1")
            .registerMxRecord("examplebis.local", "127.0.0.1")
            .registerMxRecord("127.0.0.1", "127.0.0.1");
        domainList = new MemoryDomainList(dnsService);
        domainList.configure(DomainListConfiguration.builder()
            .autoDetect(false)
            .autoDetectIp(false)
            .build());
        domainList.addDomain(Domain.of("examplebis.local"));
        usersRepository = MemoryUsersRepository.withVirtualHosting(domainList);
        usersRepository.addUser(Username.of("bob@examplebis.local"), "pwd");
        usersRepository.addUser(Username.of("cedric@examplebis.local"), "pwd");

        fileSystem = FileSystemImpl.forTestingWithConfigurationFromClasspath();
    }

    @AfterEach
    void tearDown() {
        lmtpServerFactory.destroy();
    }

    private MockProtocolHandlerLoader.Builder createMockProtocolHandlerLoaderBase() {
        MemoryRecipientRewriteTable rewriteTable = new MemoryRecipientRewriteTable();
        rewriteTable.setConfiguration(RecipientRewriteTableConfiguration.DEFAULT_ENABLED);
        AliasReverseResolver aliasReverseResolver = new AliasReverseResolverImpl(rewriteTable);
        CanSendFrom canSendFrom = new CanSendFromImpl(aliasReverseResolver);
        return MockProtocolHandlerLoader.builder()
            .put(binder -> binder.bind(DomainList.class).toInstance(domainList))
            .put(binder -> binder.bind(RecipientRewriteTable.class).toInstance(rewriteTable))
            .put(binder -> binder.bind(CanSendFrom.class).toInstance(canSendFrom))
            .put(binder -> binder.bind(FileSystem.class).toInstance(fileSystem))
            .put(binder -> binder.bind(DNSService.class).toInstance(dnsService))
            .put(binder -> binder.bind(UsersRepository.class).toInstance(usersRepository))
            .put(binder -> binder.bind(MetricFactory.class).to(RecordingMetricFactory.class))
            .put(binder -> binder.bind(UserEntityValidator.class).toInstance(UserEntityValidator.NOOP));
    }

    private LMTPServerFactory createLMTPServer(MockProtocolHandlerLoader loader, String configuration) throws Exception {
        return createLMTPServer(loader, ConfigLoader.getConfig(ClassLoader.getSystemResourceAsStream(configuration)));
    }

    private LMTPServerFactory createLMTPServer(MockProtocolHandlerLoader loader, HierarchicalConfiguration<ImmutableNode> configuration) throws Exception {
        LMTPServerFactory lmtpServerFactory = new LMTPServerFactory(dnsService, loader, fileSystem, new RecordingMetricFactory());
        lmtpServerFactory.setEncryptionFactory(new LegacyJavaEncryptionFactory(fileSystem));
        lmtpServerFactory.configure(configuration);
        lmtpServerFactory.init();
        return lmtpServerFactory;
    }

    @Nested
    class MailetContainerTest {
        private RecordingMailProcessor recordingMailProcessor;

        @BeforeEach
        void setUp()  throws Exception {
            recordingMailProcessor = new RecordingMailProcessor();
            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailProcessor.class).toInstance(recordingMailProcessor))
                .build(), "lmtpmailet.xml");
        }

        @Test
        void emailShouldTriggerTheMailProcessing() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server); // needed to synchronize
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap((".").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);

            assertThat(recordingMailProcessor.getMails()).hasSize(1);
        }

        @Test
        void receivedHeaderShouldHoldTheHostNameOfTheClient() throws Exception {
            // Only the name of the client is to resolve to its address
            dnsService.dropRecord("127.0.0.1");
            dnsService.dropRecord("localhost");
            dnsService.dropRecord("examplebis.local");
            dnsService.registerRecord("client.sender.tld", InetAddress.getByName("127.0.0.1"), "client.sender.tld");

            // The resolution is asynchronous: nothing guarantees that it is over by the time of the first message
            Awaitility.await().untilAsserted(() -> {
                sendWithARepeatedRecipient();
                assertThat(recordingMailProcessor.receivedHeaders.getLast())
                    .startsWith("from client.sender.tld (");
            });
        }

        @Test
        void dataShouldHaveAReturnCodePerRecipient() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <cedric@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server); // needed to synchronize
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap((".").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            byte[] dataResponse = readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));

            assertThat(new String(dataResponse, StandardCharsets.UTF_8))
                .contains("250 2.6.0 Message received <bob@examplebis.local>\r\n" +
                    "250 2.6.0 Message received <cedric@examplebis.local>");
        }

        @Test
        void dataShouldHaveOneReplyPerAcceptedRcptEvenWhenRepeated() throws Exception {
            String replies = sendWithARepeatedRecipient();

            assertThat(replies).startsWith(
                "250 2.6.0 Message received <bob@examplebis.local>\r\n" +
                "250 2.6.0 Message received <bob@examplebis.local>\r\n");
            assertThat(recordingMailProcessor.getMails())
                .singleElement()
                .satisfies(Throwing.consumer(mail -> assertThat(mail.getRecipients()).containsExactly(new MailAddress("bob@examplebis.local"))));
        }
    }

    @Nested
    class ClientDisconnectionTest {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch interrupted = new CountDownLatch(1);
        private final CountDownLatch dnsAnswer = new CountDownLatch(1);

        @BeforeEach
        void setUp() throws Exception {
            dnsService = new InMemoryDNSService() {
                @Override
                public Optional<String> getConfirmedHostName(InetAddress address) {
                    started.countDown();
                    try {
                        dnsAnswer.await();
                    } catch (InterruptedException e) {
                        interrupted.countDown();
                    }
                    return Optional.empty();
                }
            };
            HierarchicalConfiguration<ImmutableNode> configuration = ConfigLoader.getConfig(ClassLoader.getSystemResourceAsStream("lmtpmailet.xml"));
            // Way longer than the test: the timeout is not what interrupts the resolution
            configuration.setProperty("lmtpserver.reverseDns.timeout", "10m");
            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailProcessor.class).toInstance(new RecordingMailProcessor()))
                .build(), configuration);
        }

        @AfterEach
        void releaseTheResolution() {
            dnsAnswer.countDown();
        }

        @Test
        @Timeout(60)
        void hostNameResolutionShouldBeInterruptedWhenTheClientDisconnects() throws Exception {
            try (SocketChannel server = SocketChannel.open()) {
                server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
                readBytes(server);
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            }

            assertThat(interrupted.await(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Nested
    class RefusingMessageHookTest {
        private RecordingMailProcessor recordingMailProcessor;

        @BeforeEach
        void setUp()  throws Exception {
            recordingMailProcessor = new RecordingMailProcessor();
            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailProcessor.class).toInstance(recordingMailProcessor))
                .build(), "lmtpmailetrefusinghook.xml");
        }

        @Test
        void refusingHookShouldAnswerOncePerRecipientAndSkipTheMailProcessing() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <cedric@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server); // needed to synchronize
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody\r\n.\r\n").getBytes(StandardCharsets.UTF_8)));
            byte[] dataResponse = readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            byte[] mailResponse = readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));

            assertThat(new String(dataResponse, StandardCharsets.UTF_8).trim())
                .isEqualTo("554 5.7.1 Refused by hook\r\n554 5.7.1 Refused by hook");
            assertThat(new String(mailResponse, StandardCharsets.UTF_8))
                .startsWith("250");
            assertThat(recordingMailProcessor.getMails()).isEmpty();
        }
    }

    @Nested
    class MaxMessageSizeTest {
        private InMemoryMailboxManager mailboxManager;

        @BeforeEach
        void setUp()  throws Exception {
            mailboxManager = InMemoryIntegrationResources.defaultResources().getMailboxManager();

            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailboxManager.class).annotatedWith(Names.named("mailboxmanager")).toInstance(mailboxManager))
                .build(), "lmtpsmallsize.xml");
        }

        @Test
        void oversizedMessageShouldNotBeDeliveredAndAnsweredOncePerRecipient() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <cedric@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server); // needed to synchronize
            server.write(ByteBuffer.wrap(("header:value\r\n\r\n" + "body line\r\n".repeat(200) + ".\r\n").getBytes(StandardCharsets.UTF_8)));
            byte[] dataResponse = readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));

            assertThat(new String(dataResponse, StandardCharsets.UTF_8).trim())
                .matches("552 5\\.3\\.4 [^\r\n]*\r\n552 5\\.3\\.4 [^\r\n]*");
            for (String user : List.of("bob@examplebis.local", "cedric@examplebis.local")) {
                Username username = Username.of(user);
                MailboxSession systemSession = mailboxManager.createSystemSession(username);
                assertThat(Mono.from(mailboxManager.mailboxExists(MailboxPath.inbox(username), systemSession)).block())
                    .as("no INBOX is created as nothing is delivered")
                    .isFalse();
            }
        }
    }

    @Nested
    class MaxRcptTest {
        @ParameterizedTest
        @ValueSource(strings = {"lmtpmaxrcpt.xml", "lmtpmailetmaxrcpt.xml"})
        void recipientsOverMaxRcptShouldBeTemporarilyRejected(String configuration) throws Exception {
            assertThat(replyToThirdRecipient(configuration)).startsWith("452 4.5.3");
        }

        @ParameterizedTest
        @ValueSource(strings = {"lmtp.xml", "lmtpmailet.xml"})
        void recipientsShouldNotBeLimitedWithoutMaxRcptHandler(String configuration) throws Exception {
            assertThat(replyToThirdRecipient(configuration)).startsWith("250");
        }

        private String replyToThirdRecipient(String configuration) throws Exception {
            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailProcessor.class).toInstance(new RecordingMailProcessor()))
                .put(binder -> binder.bind(MailboxManager.class).annotatedWith(Names.named("mailboxmanager")).toInstance(mock(MailboxManager.class)))
                .build(), configuration);
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            for (int i = 0; i < 2; i++) {
                server.write(ByteBuffer.wrap("RCPT TO: <bob@examplebis.local>\r\n".getBytes(StandardCharsets.UTF_8)));
                assertThat(new String(readBytes(server), StandardCharsets.UTF_8)).startsWith("250");
            }
            server.write(ByteBuffer.wrap("RCPT TO: <cedric@examplebis.local>\r\n".getBytes(StandardCharsets.UTF_8)));
            return new String(readBytes(server), StandardCharsets.UTF_8);
        }
    }

    @Nested
    class DSNTest {
        private RecordingMailProcessor recordingMailProcessor;

        @BeforeEach
        void setUp()  throws Exception {
            recordingMailProcessor = new RecordingMailProcessor();
            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailProcessor.class).toInstance(recordingMailProcessor))
                .build(), "lmtpdsn.xml");
        }

        @Test
        void emailShouldTriggerTheMailProcessing() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + "> RET=HDRS ENVID=QQ314159\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local> NOTIFY=SUCCESS,FAILURE,DELAY ORCPT=rfc822;orcpt1@localhost\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap((".").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);

            assertThat(recordingMailProcessor.getMails())
                .first()
                .extracting(Mail::dsnParameters)
                .satisfies(Throwing.consumer(maybeDSN -> assertThat(maybeDSN)
                    .isEqualTo(DsnParameters.builder()
                        .envId(DsnParameters.EnvId.of("QQ314159"))
                        .ret(DsnParameters.Ret.HDRS)
                        .addRcptParameter(new MailAddress("bob@examplebis.local"), DsnParameters.RecipientDsnParameters.of(
                            EnumSet.of(SUCCESS, FAILURE, DELAY), new MailAddress("orcpt1@localhost")))
                        .build())));
        }

        @Test
        void lhloShouldAdvertizeDSN() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));

            assertThat(new String(readBytes(server), StandardCharsets.UTF_8)).contains("250 DSN\r\n");
        }
    }

    @Nested
    class NormalDSNTest {
        private InMemoryMailboxManager mailboxManager;

        @BeforeEach
        void setUp()  throws Exception {
            mailboxManager = InMemoryIntegrationResources.defaultResources().getMailboxManager();

            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailboxManager.class).annotatedWith(Names.named("mailboxmanager")).toInstance(mailboxManager))
                .build(), "lmtpnormaldsn.xml");
        }

        @Test
        void dsnMessagesShouldBeWellReceived() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + "> RET=HDRS ENVID=QQ314159\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local> NOTIFY=SUCCESS,FAILURE,DELAY ORCPT=rfc822;orcpt1@localhost\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap((".").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);

            Username username = Username.of("bob@examplebis.local");
            MailboxSession systemSession = mailboxManager.createSystemSession(username);
            assertThatCode(() ->
                assertThat(Flux.from(mailboxManager.getMailbox(MailboxPath.inbox(username), systemSession)
                    .listMessagesMetadata(MessageRange.all(), systemSession))
                    .count()
                    .block())
                    .isEqualTo(1))
                .doesNotThrowAnyException();
        }
    }

    @Nested
    class ThrowingTest {
        @BeforeEach
        void setUp()  throws Exception {
            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailProcessor.class).toInstance(new ThrowingMailProcessor()))
                .build(), "lmtpmailet.xml");
        }

        @Test
        void emailShouldTriggerTheMailProcessing() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap((".").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            byte[] dataResponse = readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);

            assertThat(new String(dataResponse, StandardCharsets.UTF_8))
                .startsWith("451 4.0.0 Temporary error deliver message");
        }

        @Test
        void dataShouldHaveAReturnCodePerRecipient() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <cedric@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server); // needed to synchronize
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap((".").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            byte[] dataResponse = readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));

            assertThat(new String(dataResponse, StandardCharsets.UTF_8))
                .contains("451 4.0.0 Temporary error deliver message <bob@examplebis.local>\r\n" +
                    "451 4.0.0 Temporary error deliver message <cedric@examplebis.local>");
        }
    }

    @Nested
    class ThrowingOverQuotaExceptionTest {
        private InMemoryMailboxManager mailboxManager;

        @BeforeEach
        void setUp()  throws Exception {
            mailboxManager = mock(InMemoryMailboxManager.class);

            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailboxManager.class).annotatedWith(Names.named("mailboxmanager")).toInstance(mailboxManager))
                .build(), "lmtpnormaldsn.xml");
        }

        @Test
        void shouldHandleOverQuotaException() throws Exception {
            MessageManager messageManager = mock(MessageManager.class);
            MailboxSession mailboxSession = mock(MailboxSession.class);

            when(mailboxManager.createSystemSession(any(Username.class))).thenReturn(mailboxSession);
            when(mailboxManager.mailboxExists(any(), any())).thenReturn(Mono.just(true));
            when(mailboxManager.getMailbox(any(MailboxPath.class), any())).thenReturn(messageManager);
            when(messageManager.appendMessage(any(), any(MailboxSession.class)))
                .thenThrow(new OverQuotaException("You have exceeded your quota", QuotaCountLimit.count(0),
                    QuotaCountUsage.count(0)));

            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <cedric@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server); // needed to synchronize
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap((".").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            byte[] dataResponse = readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));

            assertThat(new String(dataResponse, StandardCharsets.UTF_8))
                .contains("552 5.2.2 Over Quota error when delivering message to <bob@examplebis.local>\r\n" +
                    "552 5.2.2 Over Quota error when delivering message to <cedric@examplebis.local>");
        }
    }

    @Nested
    class NormalTest {
        private InMemoryMailboxManager mailboxManager;

        @BeforeEach
        void setUp()  throws Exception {
            mailboxManager = InMemoryIntegrationResources.defaultResources().getMailboxManager();

            lmtpServerFactory = createLMTPServer(createMockProtocolHandlerLoaderBase()
                .put(binder -> binder.bind(MailboxManager.class).annotatedWith(Names.named("mailboxmanager")).toInstance(mailboxManager))
                .build(), "lmtp.xml");
        }

        @Test
        void emailsShouldWellBeReceived() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server); // needed to synchronize
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap((".").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));

            Username username = Username.of("bob@examplebis.local");
            MailboxSession systemSession = mailboxManager.createSystemSession(username);
            assertThatCode(() ->
                assertThat(Flux.from(mailboxManager.getMailbox(MailboxPath.inbox(username), systemSession)
                    .listMessagesMetadata(MessageRange.all(), systemSession))
                    .count()
                    .block())
                    .isEqualTo(1))
                .doesNotThrowAnyException();
            assertThat(
                IOUtils.toString(mailboxManager.getMailbox(MailboxPath.inbox(username), systemSession)
                    .getMessages(MessageRange.all(), FetchGroup.FULL_CONTENT, systemSession)
                    .next()
                    .getFullContent()
                    .getInputStream(), StandardCharsets.UTF_8))
                .endsWith("header:value\r\n\r\nbody\r\n");
        }

        @Test
        void dataShouldHaveAReturnCodePerRecipient() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("RCPT TO: <cedric@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server);
            server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
            readBytes(server); // needed to synchronize
            server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap((".").getBytes(StandardCharsets.UTF_8)));
            server.write(ByteBuffer.wrap(("\r\n").getBytes(StandardCharsets.UTF_8)));
             byte[] dataResponse = readBytes(server);
            server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));

            assertThat(new String(dataResponse, StandardCharsets.UTF_8))
                .contains("250 2.6.0 Message received <bob@examplebis.local>\r\n" +
                    "250 2.6.0 Message received <cedric@examplebis.local>");
        }

        @Test
        void dataShouldHaveOneReplyPerAcceptedRcptEvenWhenRepeated() throws Exception {
            String replies = sendWithARepeatedRecipient();

            assertThat(replies).startsWith(
                "250 2.6.0 Message received <bob@examplebis.local>\r\n" +
                "250 2.6.0 Message received <bob@examplebis.local>\r\n");
            Username username = Username.of("bob@examplebis.local");
            MailboxSession systemSession = mailboxManager.createSystemSession(username);
            assertThat(Flux.from(mailboxManager.getMailbox(MailboxPath.inbox(username), systemSession)
                    .listMessagesMetadata(MessageRange.all(), systemSession))
                .count()
                .block())
                .isEqualTo(1);
        }

        @Test
        void ehloShouldBeRejected() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("EHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            assertThat(new String(readBytes(server), StandardCharsets.UTF_8))
                .contains("500 Unable to process request: the command is unknown");
        }

        @Test
        void heloShouldBeRejected() throws Exception {
            SocketChannel server = SocketChannel.open();
            server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
            readBytes(server);

            server.write(ByteBuffer.wrap(("HELO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
            assertThat(new String(readBytes(server), StandardCharsets.UTF_8))
                .contains("500 Unable to process request: the command is unknown");
        }
    }

    private String sendWithARepeatedRecipient() throws IOException {
        SocketChannel server = SocketChannel.open();
        server.connect(new InetSocketAddress(LOCALHOST_IP, getLmtpPort(lmtpServerFactory)));
        readBytes(server);

        server.write(ByteBuffer.wrap(("LHLO " + DOMAIN + "\r\n").getBytes(StandardCharsets.UTF_8)));
        readBytes(server);
        server.write(ByteBuffer.wrap(("MAIL FROM: <bob@" + DOMAIN + ">\r\n").getBytes(StandardCharsets.UTF_8)));
        readBytes(server);
        server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
        readBytes(server);
        server.write(ByteBuffer.wrap(("RCPT TO: <bob@examplebis.local>\r\n").getBytes(StandardCharsets.UTF_8)));
        readBytes(server);
        server.write(ByteBuffer.wrap(("DATA\r\n").getBytes(StandardCharsets.UTF_8)));
        readBytes(server);
        // NOOP pipelined after the end of data: its reply must come after the two DATA replies
        server.write(ByteBuffer.wrap(("header:value\r\n\r\nbody\r\n.\r\nNOOP\r\n").getBytes(StandardCharsets.UTF_8)));

        String replies = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> readUntilNoopReply(server));
        server.write(ByteBuffer.wrap(("QUIT\r\n").getBytes(StandardCharsets.UTF_8)));
        return replies;
    }

    private String readUntilNoopReply(SocketChannel server) throws IOException {
        StringBuilder replies = new StringBuilder();
        ByteBuffer buffer = ByteBuffer.allocate(1024);
        while (!replies.toString().contains("2.0.0")) {
            buffer.clear();
            int read = server.read(buffer);
            if (read < 0) {
                break;
            }
            replies.append(new String(buffer.array(), 0, read, StandardCharsets.UTF_8));
        }
        return replies.toString();
    }

    private byte[] readBytes(SocketChannel channel) throws IOException {
        ByteBuffer line = ByteBuffer.allocate(1024);
        channel.read(line);
        line.rewind();
        byte[] bline = new byte[line.remaining()];
        line.get(bline);
        return bline;
    }
}