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
package org.apache.james.backends.rabbitmq;

import static org.apache.james.backends.rabbitmq.RabbitMQFixture.DEFAULT_MANAGEMENT_CREDENTIAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.FileInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

import org.junit.jupiter.api.Test;

class RabbitMQConnectionFactoryTest {
    @Test
    void creatingAFactoryShouldWorkWhenConfigurationIsValid() {
        RabbitMQConfiguration rabbitMQConfiguration = RabbitMQConfiguration.builder()
            .amqpUri(URI.create("amqp://james:james@rabbitmqhost:5672"))
            .managementUri(URI.create("http://james:james@rabbitmqhost:15672/api/"))
            .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
            .build();

        new RabbitMQConnectionFactory(rabbitMQConfiguration);
    }

    @Test
    void creatingAFactoryShouldWorkWhenConfigurationIsValidWithSSl() {
        RabbitMQConfiguration.SSLConfiguration sslConfiguration = RabbitMQConfiguration.SSLConfiguration.builder()
                .strategyOverride(RabbitMQConfiguration.SSLConfiguration.SSLTrustStore.of(Paths.get("src", "test", "resources", "test-truststore-password-password").toString(), "password"))
                .defaultHostNameVerifier()
                .sslKeyStore(Optional.of(RabbitMQConfiguration.SSLConfiguration.SSLKeyStore.of(Paths.get("src", "test", "resources", "test-keystore-password-password").toString(), "password")))
                .build();

        RabbitMQConfiguration rabbitMQConfiguration = RabbitMQConfiguration.builder()
                .amqpUri(URI.create("amqp://james:james@rabbitmqhost:5672"))
                .managementUri(URI.create("http://james:james@rabbitmqhost:15672/api/"))
                .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
                .useSsl(true)
                .sslConfiguration(sslConfiguration)
                .build();

        new RabbitMQConnectionFactory(rabbitMQConfiguration);
    }

    @Test
    void creatingAFactoryShouldThrowWhenConfigurationIsInvalid() {
        RabbitMQConfiguration rabbitMQConfiguration = RabbitMQConfiguration.builder()
            .amqpUri(URI.create("badprotocol://james:james@rabbitmqhost:5672"))
            .managementUri(URI.create("http://james:james@rabbitmqhost:15672/api/"))
            .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
            .build();

        assertThatThrownBy(() -> new RabbitMQConnectionFactory(rabbitMQConfiguration))
            .isInstanceOf(RuntimeException.class);
    }

    @Test
    void createShouldFailWhenConnectionCantBeDone() {
        RabbitMQConfiguration rabbitMQConfiguration = RabbitMQConfiguration.builder()
                .amqpUri(URI.create("amqp://james:james@rabbitmqhost:5672"))
                .managementUri(URI.create("http://james:james@rabbitmqhost:15672/api/"))
                .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
                .maxRetries(1)
                .minDelayInMs(1)
                .build();

        RabbitMQConnectionFactory rabbitMQConnectionFactory = new RabbitMQConnectionFactory(rabbitMQConfiguration);

        assertThatThrownBy(rabbitMQConnectionFactory::create)
            .isInstanceOf(RuntimeException.class);
    }

    @Test
    void creatingAFactoryShouldFailWhenTrustStoreFileisEmpty() {
        RabbitMQConfiguration.SSLConfiguration sslConfiguration = RabbitMQConfiguration.SSLConfiguration.builder()
                .strategyOverride(RabbitMQConfiguration.SSLConfiguration.SSLTrustStore.of(Paths.get("src", "test", "resources", "empty-store").toString(), "password"))
                .defaultHostNameVerifier()
                .build();

        RabbitMQConfiguration rabbitMQConfiguration = RabbitMQConfiguration.builder()
                .amqpUri(URI.create("amqp://james:james@rabbitmqhost:5672"))
                .managementUri(URI.create("http://james:james@rabbitmqhost:15672/api/"))
                .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
                .maxRetries(1)
                .minDelayInMs(1)
                .useSsl(true)
                .sslConfiguration(sslConfiguration)
                .build();

        assertThatThrownBy(() -> new RabbitMQConnectionFactory(rabbitMQConfiguration))
                .isInstanceOf(RuntimeException.class)
                .hasCause(new IOException("Tag number over 30 is not supported"));
    }

    @Test
    void creatingAFactoryShouldFailWhenTrustStorePasswordIsIncorrect() {
        RabbitMQConfiguration.SSLConfiguration sslConfiguration = RabbitMQConfiguration.SSLConfiguration.builder()
                .strategyOverride(RabbitMQConfiguration.SSLConfiguration.SSLTrustStore.of(Paths.get("src", "test", "resources", "test-truststore-password-password").toString(), "wrong-password"))
                .defaultHostNameVerifier()
                .build();

        RabbitMQConfiguration rabbitMQConfiguration = RabbitMQConfiguration.builder()
                .amqpUri(URI.create("amqp://james:james@rabbitmqhost:5672"))
                .managementUri(URI.create("http://james:james@rabbitmqhost:15672/api/"))
                .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
                .maxRetries(1)
                .minDelayInMs(1)
                .useSsl(true)
                .sslConfiguration(sslConfiguration)
                .build();

        assertThatThrownBy(() -> new RabbitMQConnectionFactory(rabbitMQConfiguration))
                .isInstanceOf(RuntimeException.class)
                .hasCause(new IOException("keystore password was incorrect"));
    }

    @Test
    void creatingAFactoryShouldFailWhenKeyStoreIsEmpty() {
        RabbitMQConfiguration.SSLConfiguration sslConfiguration = RabbitMQConfiguration.SSLConfiguration.builder()
                .strategyOverride(RabbitMQConfiguration.SSLConfiguration.SSLTrustStore.of(Paths.get("src", "test", "resources", "test-truststore-password-password").toString(), "password"))
                .defaultHostNameVerifier()
                .sslKeyStore(Optional.of(RabbitMQConfiguration.SSLConfiguration.SSLKeyStore.of(Paths.get("src", "test", "resources", "empty-store").toString(), "password")))
                .build();

        RabbitMQConfiguration rabbitMQConfiguration = RabbitMQConfiguration.builder()
                .amqpUri(URI.create("amqp://james:james@rabbitmqhost:5672"))
                .managementUri(URI.create("http://james:james@rabbitmqhost:15672/api/"))
                .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
                .maxRetries(1)
                .minDelayInMs(1)
                .useSsl(true)
                .sslConfiguration(sslConfiguration)
                .build();

        assertThatThrownBy(() -> new RabbitMQConnectionFactory(rabbitMQConfiguration))
                .isInstanceOf(RuntimeException.class)
                .hasCause(new IOException("Tag number over 30 is not supported"));
    }

    @Test
    void creatingAFactoryShouldFailWhenKeyStorePasswordIsIncorrect() {
        RabbitMQConfiguration.SSLConfiguration sslConfiguration = RabbitMQConfiguration.SSLConfiguration.builder()
                .strategyOverride(RabbitMQConfiguration.SSLConfiguration.SSLTrustStore.of(Paths.get("src", "test", "resources", "test-truststore-password-password").toString(), "password"))
                .defaultHostNameVerifier()
                .sslKeyStore(Optional.of(RabbitMQConfiguration.SSLConfiguration.SSLKeyStore.of(Paths.get("src", "test", "resources", "test-keystore-password-password").toString(), "wrong-password")))
                .build();

        RabbitMQConfiguration rabbitMQConfiguration = RabbitMQConfiguration.builder()
                .amqpUri(URI.create("amqp://james:james@rabbitmqhost:5672"))
                .managementUri(URI.create("http://james:james@rabbitmqhost:15672/api/"))
                .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
                .maxRetries(1)
                .minDelayInMs(1)
                .useSsl(true)
                .sslConfiguration(sslConfiguration)
                .build();

        assertThatThrownBy(() -> new RabbitMQConnectionFactory(rabbitMQConfiguration))
                .isInstanceOf(RuntimeException.class)
                .hasCause(new IOException("keystore password was incorrect"));
    }

    @Test
    void amqpsUriShouldUseTheConfiguredTrustStoreWhenSslIsNotEnabled() throws Exception {
        RabbitMQConfiguration.SSLConfiguration sslConfiguration = RabbitMQConfiguration.SSLConfiguration.builder()
            .strategyOverride(RabbitMQConfiguration.SSLConfiguration.SSLTrustStore.of(Paths.get("src", "test", "resources", "localhost-server-truststore").toString(), "password"))
            .defaultHostNameVerifier()
            .build();

        // localhost may resolve to several addresses, each of them being tried
        assertThat(completedTlsHandshakes("localhost", Optional.of(sslConfiguration))).isPositive();
    }

    @Test
    void amqpsUriShouldCheckTheHostNameWhenSslIsNotEnabled() throws Exception {
        RabbitMQConfiguration.SSLConfiguration sslConfiguration = RabbitMQConfiguration.SSLConfiguration.builder()
            .strategyOverride(RabbitMQConfiguration.SSLConfiguration.SSLTrustStore.of(Paths.get("src", "test", "resources", "localhost-server-truststore").toString(), "password"))
            .defaultHostNameVerifier()
            .build();

        assertThat(completedTlsHandshakes("127.0.0.1", Optional.of(sslConfiguration))).isZero();
    }

    @Test
    void amqpsUriShouldRejectAnUntrustedCertificateWhenSslIsNotEnabled() throws Exception {
        assertThat(completedTlsHandshakes("localhost", Optional.empty())).isZero();
    }

    private int completedTlsHandshakes(String host, Optional<RabbitMQConfiguration.SSLConfiguration> sslConfiguration) throws Exception {
        char[] password = "password".toCharArray();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (FileInputStream inputStream = new FileInputStream(Paths.get("src", "test", "resources", "localhost-server-keystore").toFile())) {
            keyStore.load(inputStream, password);
        }
        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, password);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keyManagerFactory.getKeyManagers(), null, null);

        AtomicInteger completedHandshakes = new AtomicInteger();
        try (SSLServerSocket serverSocket = (SSLServerSocket) serverContext.getServerSocketFactory().createServerSocket(0)) {
            Thread acceptingThread = new Thread(() -> {
                while (!serverSocket.isClosed()) {
                    try (SSLSocket socket = (SSLSocket) serverSocket.accept()) {
                        socket.startHandshake();
                        completedHandshakes.incrementAndGet();
                    } catch (IOException e) {
                        // handshake refused by the client, or server closed
                    }
                }
            });
            acceptingThread.setDaemon(true);
            acceptingThread.start();

            RabbitMQConfiguration.Builder configurationBuilder = RabbitMQConfiguration.builder()
                .amqpUri(URI.create("amqps://james:james@" + host + ":" + serverSocket.getLocalPort()))
                .managementUri(URI.create("http://james:james@localhost:15672/api/"))
                .managementCredentials(DEFAULT_MANAGEMENT_CREDENTIAL)
                .maxRetries(0)
                .minDelayInMs(1)
                .handshakeTimeoutInMs(500)
                .connectionTimeoutInMs(1000);
            sslConfiguration.ifPresent(configurationBuilder::sslConfiguration);

            assertThatThrownBy(new RabbitMQConnectionFactory(configurationBuilder.build())::create)
                .isInstanceOf(RuntimeException.class);
        }
        return completedHandshakes.get();
    }
}
