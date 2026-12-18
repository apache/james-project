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

package org.apache.james.mailets;

import static org.apache.james.MemoryJamesServerMain.SMTP_ONLY_MODULE;
import static org.apache.james.mailets.configuration.Constants.DEFAULT_DOMAIN;
import static org.apache.james.mailets.configuration.Constants.LOCALHOST_IP;
import static org.apache.james.mailets.configuration.Constants.PASSWORD;
import static org.apache.james.mailets.configuration.Constants.awaitAtMostOneMinute;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import org.apache.james.core.MailAddress;
import org.apache.james.mailets.configuration.MailetConfiguration;
import org.apache.james.mailets.configuration.ProcessorConfiguration;
import org.apache.james.mailets.configuration.SmtpConfiguration;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.modules.protocols.SmtpGuiceProbe;
import org.apache.james.protocols.netty.NettyServer;
import org.apache.james.protocols.smtp.SMTPConfigurationImpl;
import org.apache.james.protocols.smtp.SMTPProtocol;
import org.apache.james.protocols.smtp.SMTPProtocolHandlerChain;
import org.apache.james.protocols.smtp.hook.HookResult;
import org.apache.james.protocols.smtp.hook.MessageHook;
import org.apache.james.smtpserver.fastfail.MaxRcptHandler;
import org.apache.james.transport.mailets.RemoteDelivery;
import org.apache.james.transport.matchers.All;
import org.apache.james.utils.DataProbeImpl;
import org.apache.james.utils.SMTPMessageSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

class MaxRcptRemoteDeliveryIntegrationTest {
    private static final String RELAY_DOMAIN = "james.com";
    private static final String FROM = "from@" + RELAY_DOMAIN;
    private static final int MAX_RCPT = 2;
    private static final int RECIPIENTS = 5;

    @RegisterExtension
    public SMTPMessageSender messageSender = new SMTPMessageSender(RELAY_DOMAIN);

    private final List<List<MailAddress>> received = new CopyOnWriteArrayList<>();
    private NettyServer destination;
    private TemporaryJamesServer relay;

    @BeforeEach
    void setUp() throws Exception {
        MaxRcptHandler maxRcptHandler = new MaxRcptHandler();
        maxRcptHandler.setMaxRcpt(MAX_RCPT);
        MessageHook messageHook = (session, mail) -> {
            received.add(List.copyOf(mail.getRecipients()));
            return HookResult.OK;
        };

        destination = new NettyServer.Factory()
            .protocol(new SMTPProtocol(new SMTPProtocolHandlerChain(new RecordingMetricFactory(), maxRcptHandler, messageHook), new SMTPConfigurationImpl()))
            .build();
        destination.setListenAddresses(new InetSocketAddress(LOCALHOST_IP, 0));
        destination.bind();
    }

    @AfterEach
    void tearDown() {
        if (relay != null) {
            relay.shutdown();
        }
        destination.unbind();
    }

    @Test
    void mailShouldReachAllTheRecipientsWhenMoreThanMaxRcpt(@TempDir File relayFolder) throws Exception {
        relay = TemporaryJamesServer.builder()
            .withBase(SMTP_ONLY_MODULE)
            .withMailetContainer(TemporaryJamesServer.simpleMailetContainerConfiguration()
                .putProcessor(ProcessorConfiguration.transport()
                    .addMailet(MailetConfiguration.BCC_STRIPPER)
                    .addMailet(MailetConfiguration.builder()
                        .mailet(RemoteDelivery.class)
                        .matcher(All.class)
                        .addProperty("outgoing", "outgoing")
                        .addProperty("gateway", LOCALHOST_IP + ":" + destination.getListenAddresses().getFirst().getPort())
                        .addProperty("delayTime", "3 * 100 ms")
                        .addProperty("maxRetries", "3")
                        .addProperty("maxDnsProblemRetries", "0")
                        .addProperty("deliveryThreads", "1")
                        .addProperty("sendpartial", "true"))))
            .withSmtpConfiguration(SmtpConfiguration.builder()
                .withAutorizedAddresses("0.0.0.0/0.0.0.0"))
            .build(relayFolder);
        relay.start();
        relay.getProbe(DataProbeImpl.class).fluent()
            .addDomain(RELAY_DOMAIN)
            .addUser(FROM, PASSWORD);

        List<String> recipients = IntStream.range(0, RECIPIENTS)
            .mapToObj(i -> "rcpt" + i + "@" + DEFAULT_DOMAIN)
            .toList();
        messageSender.connect(LOCALHOST_IP, relay.getProbe(SmtpGuiceProbe.class).getSmtpPort())
            .sendMessageWithHeaders(FROM, recipients, "Subject: test\r\n\r\nbody");

        awaitAtMostOneMinute.untilAsserted(() -> assertThat(received.stream().flatMap(List::stream).map(MailAddress::asString))
            .containsExactlyInAnyOrderElementsOf(recipients));
        assertThat(received).allSatisfy(mail -> assertThat(mail).hasSizeLessThanOrEqualTo(MAX_RCPT));
    }
}
