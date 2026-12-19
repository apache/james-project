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

package org.apache.james;

import static org.apache.james.data.UsersRepositoryModuleChooser.Implementation.DEFAULT;
import static org.apache.james.jmap.JMAPTestingConstants.DOMAIN;
import static org.apache.james.jmap.JMAPTestingConstants.LOCALHOST_IP;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import jakarta.inject.Inject;

import org.apache.commons.net.smtp.SMTPClient;
import org.apache.james.jmap.method.EmailSubmissionSetValidation;
import org.apache.james.jmap.method.MaxRcptEmailSubmissionSetValidation;
import org.apache.james.modules.protocols.LmtpGuiceProbe;
import org.apache.james.modules.protocols.SmtpGuiceProbe;
import org.apache.james.utils.DataProbeImpl;
import org.apache.james.utils.GuiceProbe;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.google.inject.multibindings.Multibinder;

class SampleConfigurationTest {
    static class ValidationsProbe implements GuiceProbe {
        private final Set<EmailSubmissionSetValidation> validations;

        @Inject
        ValidationsProbe(Set<EmailSubmissionSetValidation> validations) {
            this.validations = validations;
        }
    }

    private static final int MAX_RCPT = 1000;

    @RegisterExtension
    static JamesServerExtension jamesServerExtension = new JamesServerBuilder<MemoryJamesConfiguration>(tmpDir -> {
            copySampleConfiguration(tmpDir.toPath().resolve("conf"));
            return MemoryJamesConfiguration.builder()
                .workingDirectory(tmpDir)
                .usersRepository(DEFAULT)
                .build();
        })
        .server(configuration -> MemoryJamesServerMain.createServer(configuration)
            .overrideWith(binder -> Multibinder.newSetBinder(binder, GuiceProbe.class)
                .addBinding()
                .to(ValidationsProbe.class)))
        .build();

    private static void copySampleConfiguration(Path conf) {
        try (InputStream keystore = ClassLoader.getSystemResourceAsStream("keystore")) {
            Files.createDirectories(conf);
            Files.copy(keystore, conf.resolve("keystore"));
            Files.copy(Path.of("sample-configuration", "usersrepository.xml"), conf.resolve("usersrepository.xml"));
            Files.writeString(conf.resolve("jmap.properties"),
                Files.readString(Path.of("sample-configuration", "jmap.properties")) + "\njmap.port=" + unusedPort() + "\n");
            for (Path file : List.of(Path.of("sample-configuration", "smtpserver.xml"),
                    Path.of("..", "distributed-app", "sample-configuration", "lmtpserver.xml"))) {
                Files.writeString(conf.resolve(file.getFileName()),
                    Files.readString(file)
                        .replaceAll("<bind>.*</bind>", "<bind>127.0.0.1:0</bind>")
                        .replace("<lmtpserver enabled=\"false\">", "<lmtpserver enabled=\"true\">"));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int unusedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @BeforeEach
    void setUp(GuiceJamesServer server) throws Exception {
        server.getProbe(DataProbeImpl.class).fluent()
            .addDomain(DOMAIN)
            .addUser("user@" + DOMAIN, "pass1");
    }

    @Test
    void smtpShouldLimitRecipients(GuiceJamesServer server) throws Exception {
        assertRecipientsAreLimited(server.getProbe(SmtpGuiceProbe.class).getSmtpPort().getValue(), "EHLO");
    }

    @Test
    void lmtpShouldLimitRecipients(GuiceJamesServer server) throws Exception {
        assertRecipientsAreLimited(server.getProbe(LmtpGuiceProbe.class).getLmtpPort(), "LHLO");
    }

    @Test
    void jmapShouldLimitRecipients(GuiceJamesServer server) {
        assertThat(server.getProbe(ValidationsProbe.class).validations)
            .hasOnlyElementsOfType(MaxRcptEmailSubmissionSetValidation.class)
            .hasSize(1);
    }

    private void assertRecipientsAreLimited(int port, String greeting) throws Exception {
        SMTPClient client = new SMTPClient();
        client.connect(LOCALHOST_IP, port);
        client.sendCommand(greeting, DOMAIN);
        client.setSender("sender@other.tld");
        for (int i = 0; i < MAX_RCPT; i++) {
            assertThat(client.rcpt("<user@" + DOMAIN + ">")).isEqualTo(250);
        }

        assertThat(client.rcpt("<user@" + DOMAIN + ">")).isEqualTo(452);
        client.disconnect();
    }
}
