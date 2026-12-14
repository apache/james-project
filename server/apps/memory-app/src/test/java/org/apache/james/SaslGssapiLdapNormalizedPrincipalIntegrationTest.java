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

import static org.apache.james.data.UsersRepositoryModuleChooser.Implementation.LDAP;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;

import org.apache.commons.net.imap.AuthenticatingIMAPClient;
import org.apache.commons.net.imap.IMAPReply;
import org.apache.james.data.DockerLdapRule;
import org.apache.james.data.LdapTestExtension;
import org.apache.james.modules.MailboxProbeImpl;
import org.apache.james.modules.protocols.ImapGuiceProbe;
import org.apache.james.protocols.api.utils.BogusSslContextFactory;
import org.apache.james.protocols.api.utils.BogusTrustManagerFactory;
import org.apache.james.protocols.sasl.kerberos.GssapiTestClient;
import org.apache.james.protocols.sasl.kerberos.KerberosTestExtension;
import org.apache.james.protocols.sasl.kerberos.KerberosTestFixture;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceLock;

// The embedded KDC temporarily replaces the JVM-wide Kerberos configuration.
@ResourceLock(KerberosTestFixture.KRB5_CONFIGURATION_RESOURCE)
class SaslGssapiLdapNormalizedPrincipalIntegrationTest {
    private static final String LDAP_USER = "james-user";
    private static final String LDAP_USER_ONLY_MAILBOX = "ldap-user-only";
    private static final String HOST = "127.0.0.1";
    private static final int MAX_SASL_ROUNDS = 10;

    // Provision Kerberos credentials before James resolves them from its server configuration.
    @Order(1)
    @RegisterExtension
    static KerberosTestExtension kerberos = new KerberosTestExtension("imap");

    @Order(2)
    @RegisterExtension
    static JamesServerExtension jamesServerExtension = new JamesServerBuilder<MemoryJamesConfiguration>(tmpDir -> {
        TemporaryJamesServer temporaryJamesServer = new TemporaryJamesServer(tmpDir);
        temporaryJamesServer.copyResources("imapserver-gssapi-ldap-normalized.xml", "imapserver.xml");
        return MemoryJamesConfiguration.builder()
            .workingDirectory(tmpDir)
            .usersRepository(LDAP)
            .build();
    })
        .server(MemoryJamesServerMain::createServer)
        .extension(new LdapTestExtension(new DockerLdapRule()))
        .lifeCycle(JamesServerExtension.Lifecycle.PER_ENCLOSING_CLASS)
        .build();

    @BeforeAll
    static void createMailboxOfTheLdapUser(GuiceJamesServer server) {
        server.getProbe(MailboxProbeImpl.class).createMailbox("#private", LDAP_USER, LDAP_USER_ONLY_MAILBOX);
    }

    @Test
    void shouldLogInAsTheUserWhoseUidIsThePrincipalName(GuiceJamesServer server) throws Exception {
        int port = server.getProbe(ImapGuiceProbe.class).getImapStartTLSPort();
        AuthenticatingIMAPClient imapClient = imapClient(port);

        try (GssapiTestClient gssapiClient = kerberos.client("imap", LDAP_USER)) {
            // The client authenticates as the Kerberos principal james-user@JAMES.TEST, of the realm of the IMAP service
            // principal. imapserver-gssapi-ldap-normalized.xml configures uid as ldapNormalizedPrincipalAttribute: the
            // realm is dropped and the entry uid=james-user (populate.ldif) gives the James user.
            // Selecting a mailbox only james-user has proves the session is james-user's.
            int replyCode = authenticate(imapClient, gssapiClient);

            assertThat(replyCode)
                .withFailMessage("Unexpected IMAP authentication reply: %s", imapClient.getReplyString())
                .isEqualTo(IMAPReply.OK);
            assertThat(imapClient.select(LDAP_USER_ONLY_MAILBOX)).isTrue();
        } finally {
            imapClient.disconnect();
        }
    }

    @Test
    void shouldRefuseAPrincipalOfSeveralComponents(GuiceJamesServer server) throws Exception {
        int port = server.getProbe(ImapGuiceProbe.class).getImapStartTLSPort();
        AuthenticatingIMAPClient imapClient = imapClient(port);

        try (GssapiTestClient gssapiClient = kerberos.client("imap", LDAP_USER + "/admin")) {
            // james-user/admin@JAMES.TEST is another principal than james-user@JAMES.TEST: it must not log in as james-user
            int replyCode = authenticate(imapClient, gssapiClient);

            assertThat(replyCode)
                .withFailMessage("Unexpected IMAP authentication reply: %s", imapClient.getReplyString())
                .isEqualTo(IMAPReply.NO);
        } finally {
            imapClient.disconnect();
        }
    }

    @Test
    void shouldRefuseAPrincipalWhoseNameNoEntryHolds(GuiceJamesServer server) throws Exception {
        int port = server.getProbe(ImapGuiceProbe.class).getImapStartTLSPort();
        AuthenticatingIMAPClient imapClient = imapClient(port);

        try (GssapiTestClient gssapiClient = kerberos.client("imap")) {
            // No entry has uid=alice. The entry of james-user holds krbPrincipalName: alice@JAMES.TEST, but only the
            // configured attribute is looked up.
            int replyCode = authenticate(imapClient, gssapiClient);

            assertThat(replyCode)
                .withFailMessage("Unexpected IMAP authentication reply: %s", imapClient.getReplyString())
                .isEqualTo(IMAPReply.NO);
        } finally {
            imapClient.disconnect();
        }
    }

    private static int authenticate(AuthenticatingIMAPClient imapClient, GssapiTestClient gssapiClient) throws Exception {
        return completeImapExchange(imapClient, gssapiClient,
            imapClient.sendCommand("AUTHENTICATE GSSAPI " + encode(gssapiClient.initialResponse())));
    }

    private static AuthenticatingIMAPClient imapClient(int port) throws Exception {
        AuthenticatingIMAPClient client = new AuthenticatingIMAPClient(false, BogusSslContextFactory.getClientContext());
        client.setTrustManager(BogusTrustManagerFactory.getTrustManagers()[0]);
        client.connect(HOST, port);
        assertThat(client.execTLS()).isTrue();
        return client;
    }

    private static byte[] imapChallenge(String reply) {
        String challenge = reply.trim().substring(1).trim();
        return challenge.isEmpty() ? new byte[0] : Base64.getDecoder().decode(challenge);
    }

    private static String encode(byte[] token) {
        return Base64.getEncoder().encodeToString(token);
    }

    private static int completeImapExchange(AuthenticatingIMAPClient imapClient, GssapiTestClient gssapiClient, int replyCode) throws Exception {
        for (int round = 0; round < MAX_SASL_ROUNDS && IMAPReply.isContinuation(replyCode); round++) {
            replyCode = imapClient.sendData(encode(gssapiClient.evaluate(imapChallenge(imapClient.getReplyString()))));
        }
        return replyCode;
    }
}
