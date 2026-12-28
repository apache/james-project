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

package org.apache.james.smtpserver;

import static org.apache.james.smtpserver.SMTPServerTestSystem.BOB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.commons.net.smtp.SMTPClient;
import org.apache.james.dnsservice.api.DNSService;
import org.apache.james.server.core.configuration.FileConfigurationProvider;
import org.apache.james.smtpserver.netty.ReverseDnsConfiguration;
import org.apache.mailet.Mail;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ClientHostNameTest {
    private static final String CLIENT_IP = "192.0.2.1";

    private final SMTPServerTestSystem testSystem = new SMTPServerTestSystem();
    private final CountDownLatch dnsAnswer = new CountDownLatch(1);
    private DNSService dns;
    private InetAddress client;

    @BeforeEach
    void setUp() throws Exception {
        client = InetAddress.getByName(CLIENT_IP);
        dns = mock(DNSService.class);
        testSystem.preSetUp();
        testSystem.smtpServer.setDnsService(dns);
        RecordingInetAddressResolverProvider.REVERSE_LOOKUPS.clear();
    }

    @AfterEach
    void tearDown() {
        dnsAnswer.countDown();
        testSystem.smtpServer.destroy();
    }

    private void start(boolean reverseDnsEnabled) throws Exception {
        start(reverseDnsEnabled, ReverseDnsConfiguration.DEFAULT_TIMEOUT);
    }

    private void start(boolean reverseDnsEnabled, Duration reverseDnsTimeout) throws Exception {
        // Behind the PROXY protocol, for the client not to be localhost
        HierarchicalConfiguration<ImmutableNode> configuration = FileConfigurationProvider.getConfig(
            ClassLoader.getSystemResourceAsStream("smtpserver-proxy.xml"));
        configuration.clearProperty("authorizedAddresses");
        configuration.setProperty("reverseDns.enabled", reverseDnsEnabled);
        configuration.setProperty("reverseDns.timeout", reverseDnsTimeout.toSeconds() + "s");
        testSystem.smtpServer.configure(configuration);
        testSystem.smtpServer.init();
    }

    private Mail receiveMail() throws Exception {
        InetSocketAddress server = testSystem.getBindedAddress();
        SMTPClient smtpClient = new SMTPClient();
        smtpClient.connect("127.0.0.1", server.getPort());
        try {
            // The PROXY header calls for no reply: the one read here is the one of EHLO
            smtpClient.sendCommand("PROXY TCP4 " + CLIENT_IP + " 127.0.0.1 4242 25\r\nEHLO helo.sender.tld");
            smtpClient.sendCommand("MAIL FROM:<alice@sender.tld>");
            smtpClient.sendCommand("RCPT TO:<" + BOB.asString() + ">");
            assertThat(smtpClient.getReplyString()).startsWith("250");
            smtpClient.sendShortMessageData("From: alice@sender.tld\r\nSubject: test\r\n\r\nbody\r\n");
            assertThat(smtpClient.getReplyString()).startsWith("250");
        } finally {
            smtpClient.disconnect();
        }
        return testSystem.queue.getLastMail();
    }

    private static String received(Mail mail) throws Exception {
        return mail.getMessage().getHeader("Received")[0];
    }

    // Otherwise the assertions on REVERSE_LOOKUPS would prove nothing
    @Test
    void reverseLookupsOfTheJdkShouldBeRecorded() throws Exception {
        start(false);
        InetAddress localhost = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});

        localhost.getHostName();

        assertThat(RecordingInetAddressResolverProvider.REVERSE_LOOKUPS).contains(localhost);
    }

    @Test
    void mailShouldHoldTheHostNameOfTheClient() throws Exception {
        when(dns.getConfirmedHostName(client)).thenReturn(Optional.of("mx.sender.tld."));
        start(true);

        // The resolution is asynchronous: nothing guarantees that it is over by the time of the first message
        Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            Mail mail = receiveMail();
            assertThat(received(mail)).startsWith("from mx.sender.tld (EHLO helo.sender.tld) ([192.0.2.1])");
            assertThat(mail.getRemoteHost()).isEqualTo("mx.sender.tld");
            assertThat(mail.getRemoteAddr()).isEqualTo(CLIENT_IP);
        });
        assertThat(RecordingInetAddressResolverProvider.REVERSE_LOOKUPS).doesNotContain(client);
    }

    @Test
    @Timeout(60)
    void mailShouldBeReceivedWhileTheDnsDoesNotAnswer() throws Exception {
        when(dns.getConfirmedHostName(client)).thenAnswer(invocation -> {
            dnsAnswer.await();
            return Optional.of("mx.sender.tld.");
        });
        start(true);

        Mail mail = receiveMail();

        assertThat(received(mail)).startsWith("from unknown (EHLO helo.sender.tld) ([192.0.2.1])");
        assertThat(mail.getRemoteHost()).isEqualTo(CLIENT_IP);
        assertThat(RecordingInetAddressResolverProvider.REVERSE_LOOKUPS).doesNotContain(client);
    }

    @Test
    @Timeout(60)
    void resolutionShouldBeInterruptedWhenTheClientDisconnects() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        when(dns.getConfirmedHostName(client)).thenAnswer(invocation -> {
            started.countDown();
            try {
                dnsAnswer.await();
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
            return Optional.empty();
        });
        // Way longer than the test: the timeout is not what interrupts the resolution
        start(true, Duration.ofMinutes(10));

        SMTPClient smtpClient = new SMTPClient();
        smtpClient.connect("127.0.0.1", testSystem.getBindedAddress().getPort());
        try {
            smtpClient.sendCommand("PROXY TCP4 " + CLIENT_IP + " 127.0.0.1 4242 25\r\nEHLO helo.sender.tld");
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            smtpClient.disconnect();
        }

        assertThat(interrupted.await(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void clientShouldNotBeResolvedWhenDisabled() throws Exception {
        start(false);

        Mail mail = receiveMail();

        assertThat(received(mail)).startsWith("from unknown (EHLO helo.sender.tld) ([192.0.2.1])");
        assertThat(mail.getRemoteHost()).isEqualTo(CLIENT_IP);
        verify(dns, never()).getConfirmedHostName(any());
        assertThat(RecordingInetAddressResolverProvider.REVERSE_LOOKUPS).doesNotContain(client);
    }
}
