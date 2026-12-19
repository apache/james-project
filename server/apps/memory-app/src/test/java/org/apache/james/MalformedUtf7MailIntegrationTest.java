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

import static io.restassured.RestAssured.given;
import static org.apache.james.data.UsersRepositoryModuleChooser.Implementation.DEFAULT;
import static org.apache.james.jmap.JMAPTestingConstants.ALICE;
import static org.apache.james.jmap.JMAPTestingConstants.ALICE_PASSWORD;
import static org.apache.james.jmap.JMAPTestingConstants.BOB;
import static org.apache.james.jmap.JMAPTestingConstants.BOB_PASSWORD;
import static org.apache.james.jmap.JMAPTestingConstants.DOMAIN;
import static org.apache.james.jmap.JMAPTestingConstants.LOCALHOST_IP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.apache.james.core.Username;
import org.apache.james.jmap.JmapGuiceProbe;
import org.apache.james.modules.TestJMAPServerModule;
import org.apache.james.modules.protocols.ImapGuiceProbe;
import org.apache.james.modules.protocols.SmtpGuiceProbe;
import org.apache.james.utils.DataProbeImpl;
import org.apache.james.utils.SMTPMessageSender;
import org.apache.james.utils.TestIMAPClient;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.common.hash.Hashing;

import io.restassured.response.ValidatableResponse;

class MalformedUtf7MailIntegrationTest {
    private static final String SENDER = "sender@" + DOMAIN;
    private static final Map<Username, String> RECIPIENTS = Map.of(ALICE, ALICE_PASSWORD, BOB, BOB_PASSWORD);

    @RegisterExtension
    static JamesServerExtension jamesServerExtension = new JamesServerBuilder<MemoryJamesConfiguration>(tmpDir ->
        MemoryJamesConfiguration.builder()
            .workingDirectory(tmpDir)
            .configurationFromClasspath()
            .usersRepository(DEFAULT)
            .build())
        .server(configuration -> MemoryJamesServerMain.createServer(configuration)
            .overrideWith(new TestJMAPServerModule()))
        .build();

    @BeforeEach
    void setUp(GuiceJamesServer server) throws Exception {
        server.getProbe(DataProbeImpl.class).fluent()
            .addDomain(DOMAIN)
            .addUser(ALICE.asString(), ALICE_PASSWORD)
            .addUser(BOB.asString(), BOB_PASSWORD);
    }

    static Stream<Named<String>> mails() {
        String addresses = "From: sender@domain.tld\r\nTo: bob@domain.tld\r\n";
        String subject = "Subject: hello\r\n";
        return Stream.of(
            Named.of("invalid subject", addresses + "Subject: =?utf-7?Q?hello_+=C3=A9?=\r\n\r\nword\r\n"),
            Named.of("truncated subject", addresses + "Subject: =?utf-7?Q?hello_=2BA?=\r\n\r\nword\r\n"),
            Named.of("attachment name", addresses + subject
                + "MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n--b\r\nContent-Type: text/plain\r\n\r\nword\r\n"
                + "--b\r\nContent-Type: application/pdf\r\nContent-Disposition: attachment; filename=\"=?utf-7?Q?+=C3=A9?=\"\r\n\r\nx\r\n--b--\r\n"),
            Named.of("sender name", "From: =?utf-7?Q?+=C3=A9?= <sender@domain.tld>\r\nTo: bob@domain.tld\r\n" + subject + "\r\nword\r\n"),
            Named.of("recipient name", "From: sender@domain.tld\r\nTo: =?utf-7?Q?+=C3=A9?= <bob@domain.tld>\r\n" + subject + "\r\nword\r\n"),
            Named.of("invalid text body", addresses + subject + body("text/plain") + "word +é\r\n"),
            Named.of("truncated text body", addresses + subject + body("text/plain") + "word +A"),
            Named.of("invalid HTML body", addresses + subject + body("text/html") + "<p>word +é</p>\r\n"),
            Named.of("truncated HTML body", addresses + subject + body("text/html") + "<p>word</p> +A"));
    }

    private static String body(String contentType) {
        return "MIME-Version: 1.0\r\nContent-Type: " + contentType + "; charset=utf-7\r\nContent-Transfer-Encoding: 8bit\r\n\r\n";
    }

    @ParameterizedTest
    @MethodSource("mails")
    void messagesWithMalformedUtf7ShouldBeReadable(String mail, GuiceJamesServer server) throws Exception {
        try (SMTPMessageSender sender = new SMTPMessageSender(DOMAIN)) {
            sender.connect(LOCALHOST_IP, server.getProbe(SmtpGuiceProbe.class).getSmtpPort())
                .sendMessageWithHeaders(SENDER, List.of(ALICE.asString(), BOB.asString()), mail);
        }

        for (Map.Entry<Username, String> recipient : RECIPIENTS.entrySet()) {
            assertReadableInImap(server, recipient.getKey(), recipient.getValue(), mail);
            assertReadableInJmap(server, recipient.getKey(), recipient.getValue());
        }
    }

    private void assertReadableInImap(GuiceJamesServer server, Username username, String password, String mail) throws Exception {
        try (TestIMAPClient client = new TestIMAPClient()) {
            client.connect(LOCALHOST_IP, server.getProbe(ImapGuiceProbe.class).getImapPort())
                .login(username, password)
                .select(TestIMAPClient.INBOX)
                .awaitMessage(Awaitility.await());

            assertThat(client.sendCommand("FETCH 1 (BODY.PEEK[])")).contains(mail);
            assertThat(client.sendCommand("FETCH 1 (ENVELOPE BODYSTRUCTURE)")).contains("OK FETCH completed.");
            Awaitility.await().untilAsserted(() -> assertThat(client.sendCommand("SEARCH SUBJECT hello")).contains("* SEARCH 1\r\n"));
            assertThat(client.sendCommand("SEARCH BODY word")).contains("* SEARCH 1\r\n");
        }
    }

    private void assertReadableInJmap(GuiceJamesServer server, Username username, String password) {
        String accountId = Hashing.sha256().hashString(username.asString(), StandardCharsets.UTF_8).toString();
        String request = """
            {
              "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
              "methodCalls": [
                ["Email/query", {"accountId": "%s", "filter": {"text": "word"}}, "c1"],
                ["Email/get", {
                  "accountId": "%s",
                  "#ids": {"resultOf": "c1", "name": "Email/query", "path": "/ids/*"},
                  "properties": ["subject", "from", "to", "preview", "textBody", "htmlBody", "attachments", "bodyValues"],
                  "fetchAllBodyValues": true
                }, "c2"]]
            }""".formatted(accountId, accountId);

        ValidatableResponse response = given()
            .port(server.getProbe(JmapGuiceProbe.class).getJmapPort().getValue())
            .auth().preemptive().basic(username.asString(), password)
            .header("Accept", "application/json; jmapVersion=rfc-8621")
            .contentType("application/json")
            .body(request)
        .when()
            .post("/jmap")
        .then()
            .statusCode(200)
            .body("methodResponses[1][0]", equalTo("Email/get"))
            .body("methodResponses[1][1].list.size()", equalTo(1));
        assertThat(response.extract().<String>path("methodResponses[1][1].list[0].subject")).startsWith("hello");
        assertThat(response.extract().<String>path("methodResponses[1][1].list[0].preview")).startsWith("word");
    }
}
