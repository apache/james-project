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

package org.apache.james.protocols.lib;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.net.URL;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Optional;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.TrustManagerFactory;

import org.apache.james.filesystem.api.FileSystem;
import org.apache.james.protocols.api.ClientAuth;
import org.apache.james.protocols.netty.Encryption;
import org.apache.james.protocols.netty.SslConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LegacyJavaEncryptionFactoryTest {
    private static final FileSystem CLASSPATH_FILE_SYSTEM = new FileSystem() {
        @Override
        public InputStream getResource(String url) throws FileNotFoundException {
            return Optional.ofNullable(ClassLoader.getSystemResourceAsStream(url))
                .orElseThrow(() -> new FileNotFoundException(url));
        }

        @Override
        public File getFile(String fileURL) throws FileNotFoundException {
            URL resource = Optional.ofNullable(ClassLoader.getSystemResource(fileURL))
                .orElseThrow(() -> new FileNotFoundException(fileURL));
            return new File(resource.getPath());
        }

        @Override
        public File getBasedir() throws FileNotFoundException {
            throw new FileNotFoundException("No basedir");
        }
    };

    private static SslConfig pemConfig(String privateKey, String certificates, String secret) {
        return new SslConfig(false, true, ClientAuth.NONE, null, null, "pem/" + privateKey, "pem/" + certificates, secret,
            null, null, null, null, null, false, Optional.empty(), Optional.empty());
    }

    @ParameterizedTest
    @CsvSource({
        "rsa-pkcs1.pem, rsa-certificate.pem, ",
        "rsa-pkcs8.pem, rsa-certificate.pem, ",
        "rsa-pkcs1-aes256.pem, rsa-certificate.pem, james",
        "rsa-pkcs1-des3.pem, rsa-certificate.pem, james",
        "rsa-pkcs8-encrypted.pem, rsa-certificate.pem, james",
        "ec-sec1.pem, ec-certificate-with-text.pem, ",
        "ec-pkcs8.pem, ec-certificate-with-text.pem, ",
        "ec-sec1-aes256.pem, ec-certificate-with-text.pem, james",
        "ec-pkcs8-encrypted.pem, ec-certificate-with-text.pem, james"
    })
    void pemKeysShouldBeUsableForTlsHandshakes(String privateKey, String certificates, String secret) throws Exception {
        Encryption encryption = new LegacyJavaEncryptionFactory(CLASSPATH_FILE_SYSTEM)
            .create(pemConfig(privateKey, certificates, secret));

        SSLEngine server = encryption.sslHandler().engine();
        SSLEngine client = clientTrusting(certificates).createSSLEngine("james.local", 993);
        client.setUseClientMode(true);

        handshake(client, server);

        assertThat(client.getSession().getPeerCertificates()[0])
            .isEqualTo(PemReader.readCertificates(CLASSPATH_FILE_SYSTEM.getResource("pem/" + certificates)).getFirst());
    }

    private static SSLContext clientTrusting(String certificates) throws Exception {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);
        X509Certificate certificate = PemReader.readCertificates(CLASSPATH_FILE_SYSTEM.getResource("pem/" + certificates)).getFirst();
        trustStore.setCertificateEntry("server", certificate);
        TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagerFactory.init(trustStore);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManagerFactory.getTrustManagers(), null);
        return context;
    }

    private static void handshake(SSLEngine client, SSLEngine server) throws Exception {
        int bufferSize = Math.max(client.getSession().getPacketBufferSize(), server.getSession().getPacketBufferSize());
        ByteBuffer clientToServer = ByteBuffer.allocate(bufferSize);
        ByteBuffer serverToClient = ByteBuffer.allocate(bufferSize);
        ByteBuffer clientApplication = ByteBuffer.allocate(client.getSession().getApplicationBufferSize());
        ByteBuffer serverApplication = ByteBuffer.allocate(server.getSession().getApplicationBufferSize());
        ByteBuffer empty = ByteBuffer.allocate(0);

        client.beginHandshake();
        server.beginHandshake();
        for (int i = 0; i < 1000 && (isHandshaking(client) || isHandshaking(server)); i++) {
            step(client, empty, clientToServer, serverToClient, clientApplication);
            step(server, empty, serverToClient, clientToServer, serverApplication);
        }
        assertThat(isHandshaking(client) || isHandshaking(server))
            .as("TLS handshake should complete")
            .isFalse();
    }

    private static void step(SSLEngine engine, ByteBuffer empty, ByteBuffer outgoing, ByteBuffer incoming, ByteBuffer application) throws Exception {
        runDelegatedTasks(engine);
        engine.wrap(empty, outgoing);
        runDelegatedTasks(engine);
        incoming.flip();
        engine.unwrap(incoming, application);
        incoming.compact();
        runDelegatedTasks(engine);
    }

    private static void runDelegatedTasks(SSLEngine engine) {
        Runnable task;
        while ((task = engine.getDelegatedTask()) != null) {
            task.run();
        }
    }

    private static boolean isHandshaking(SSLEngine engine) {
        HandshakeStatus status = engine.getHandshakeStatus();
        return status != HandshakeStatus.FINISHED && status != HandshakeStatus.NOT_HANDSHAKING;
    }
}
