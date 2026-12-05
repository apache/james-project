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

package org.apache.james.modules.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.rmi.AccessException;
import java.rmi.Remote;
import java.rmi.ServerException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

import org.apache.james.filesystem.api.JamesDirectoriesProvider;
import org.apache.james.util.Host;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.base.Splitter;

class JMXServerTest {
    private JMXServer jmxServer;

    @AfterEach
    void tearDown() {
        if (jmxServer != null) {
            jmxServer.stop();
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            return serverSocket.getLocalPort();
        }
    }

    private static JamesDirectoriesProvider directoriesProvider(Path confDirectory) {
        return new JamesDirectoriesProvider() {
            @Override
            public String getAbsoluteDirectory() {
                return confDirectory.toString();
            }

            @Override
            public String getConfDirectory() {
                return confDirectory + "/";
            }

            @Override
            public String getVarDirectory() {
                return confDirectory.toString();
            }

            @Override
            public String getRootDirectory() {
                return confDirectory.toString();
            }
        };
    }

    private JMXServer startServer(Path confDirectory, int port) {
        return startServer(confDirectory, port, !JmxConfiguration.AUTHENTICATION_DISABLED);
    }

    private JMXServer startServer(Path confDirectory, int port, boolean authenticationDisabled) {
        jmxServer = new JMXServer(new JmxConfiguration(JmxConfiguration.ENABLED, Optional.of(Host.from("127.0.0.1", port)), authenticationDisabled),
            directoriesProvider(confDirectory));
        jmxServer.start();
        return jmxServer;
    }

    private JMXServer startServerWithoutCredentialGeneration(Path confDirectory, int port, boolean authenticationDisabled) {
        String previousValue = System.getProperty(JmxConfiguration.JMX_CREDENTIAL_GENERATION_ENABLE_PROPERTY_KEY);
        System.setProperty(JmxConfiguration.JMX_CREDENTIAL_GENERATION_ENABLE_PROPERTY_KEY, "false");
        try {
            return startServer(confDirectory, port, authenticationDisabled);
        } finally {
            if (previousValue == null) {
                System.clearProperty(JmxConfiguration.JMX_CREDENTIAL_GENERATION_ENABLE_PROPERTY_KEY);
            } else {
                System.setProperty(JmxConfiguration.JMX_CREDENTIAL_GENERATION_ENABLE_PROPERTY_KEY, previousValue);
            }
        }
    }

    private static JMXConnector connectWithoutCredentials(int port) throws Exception {
        return JMXConnectorFactory.connect(new JMXServiceURL("service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi"));
    }

    @Test
    void connectorShouldNotStartWhenOnlyThePasswordFileExists(@TempDir Path confDirectory) throws Exception {
        Files.writeString(confDirectory.resolve(JmxConfiguration.PASSWORD_FILE_NAME), "james-admin secret\n");
        int port = freePort();
        startServerWithoutCredentialGeneration(confDirectory, port, !JmxConfiguration.AUTHENTICATION_DISABLED);

        assertThatThrownBy(() -> connectWithoutCredentials(port))
            .isInstanceOf(IOException.class);
    }

    @Test
    void connectorShouldNotStartWhenOnlyTheAccessFileExistsEvenWithAuthenticationDisabled(@TempDir Path confDirectory) throws Exception {
        Files.writeString(confDirectory.resolve(JmxConfiguration.ACCESS_FILE_NAME), "james-admin readwrite\n");
        int port = freePort();
        startServerWithoutCredentialGeneration(confDirectory, port, JmxConfiguration.AUTHENTICATION_DISABLED);

        assertThatThrownBy(() -> connectWithoutCredentials(port))
            .isInstanceOf(IOException.class);
    }

    @Test
    void connectorShouldNotStartWithoutCredentialFilesWhenGenerationIsOff(@TempDir Path confDirectory) throws Exception {
        int port = freePort();
        startServerWithoutCredentialGeneration(confDirectory, port, !JmxConfiguration.AUTHENTICATION_DISABLED);

        assertThatThrownBy(() -> connectWithoutCredentials(port))
            .isInstanceOf(IOException.class);
    }

    @Test
    void connectorShouldStartWithoutAuthenticationWhenExplicitlyDisabled(@TempDir Path confDirectory) throws Exception {
        int port = freePort();
        startServerWithoutCredentialGeneration(confDirectory, port, JmxConfiguration.AUTHENTICATION_DISABLED);

        try (JMXConnector connector = connectWithoutCredentials(port)) {
            assertThat(connector.getMBeanServerConnection().getMBeanCount()).isPositive();
        }
    }

    private static String[] credentials(Path confDirectory) throws Exception {
        List<String> parts = Splitter.on(' ').trimResults().splitToList(
            Files.readString(confDirectory.resolve(JmxConfiguration.PASSWORD_FILE_NAME), StandardCharsets.UTF_8));
        return new String[] {parts.get(0), parts.get(1)};
    }

    private static JMXConnector connect(Path confDirectory, int port) throws Exception {
        JMXServiceURL url = new JMXServiceURL("service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi");
        return JMXConnectorFactory.connect(url, Map.of(JMXConnector.CREDENTIALS, credentials(confDirectory)));
    }

    @Test
    void aJmxClientShouldConnectToTheStartedServer(@TempDir Path confDirectory) throws Exception {
        int port = freePort();
        startServer(confDirectory, port);

        try (JMXConnector connector = connect(confDirectory, port)) {
            assertThat(connector.getMBeanServerConnection().getMBeanCount()).isPositive();
        }
    }

    @Test
    void registryShouldRefuseToRebindTheConnectorEntry(@TempDir Path confDirectory) throws Exception {
        int port = freePort();
        startServer(confDirectory, port);
        Registry registry = LocateRegistry.getRegistry("127.0.0.1", port);
        Remote connectorStub = registry.lookup(JMXServer.JMX_RMI_REGISTRY_ENTRY);

        assertThatThrownBy(() -> registry.rebind(JMXServer.JMX_RMI_REGISTRY_ENTRY, connectorStub))
            .isInstanceOf(ServerException.class)
            .hasCauseInstanceOf(AccessException.class);
        assertThatThrownBy(() -> registry.unbind(JMXServer.JMX_RMI_REGISTRY_ENTRY))
            .isInstanceOf(ServerException.class)
            .hasCauseInstanceOf(AccessException.class);
        assertThatThrownBy(() -> registry.bind("other", connectorStub))
            .isInstanceOf(ServerException.class)
            .hasCauseInstanceOf(AccessException.class);
        assertThat(registry.list()).containsExactly(JMXServer.JMX_RMI_REGISTRY_ENTRY);
    }

    @Test
    void aJmxClientShouldConnectAgainAfterARestart(@TempDir Path confDirectory) throws Exception {
        int port = freePort();
        startServer(confDirectory, port).stop();
        startServer(confDirectory, port);

        try (JMXConnector connector = connect(confDirectory, port)) {
            assertThat(connector.getMBeanServerConnection().getMBeanCount()).isPositive();
        }
    }

    @Test
    void stopShouldClearTheRmiServerHostnameSetAtStart(@TempDir Path confDirectory) throws Exception {
        String previousValue = System.getProperty("java.rmi.server.hostname");
        System.clearProperty("java.rmi.server.hostname");
        try {
            JMXServer server = startServer(confDirectory, freePort());
            assertThat(System.getProperty("java.rmi.server.hostname")).isEqualTo("127.0.0.1");

            server.stop();

            assertThat(System.getProperty("java.rmi.server.hostname")).isNull();
        } finally {
            if (previousValue != null) {
                System.setProperty("java.rmi.server.hostname", previousValue);
            }
        }
    }

    @Test
    void failingStartShouldReleaseTheConnectorAndClearTheRmiServerHostname(@TempDir Path confDirectory) throws Exception {
        String previousValue = System.getProperty("java.rmi.server.hostname");
        System.clearProperty("java.rmi.server.hostname");
        try (ServerSocket busyPort = new ServerSocket()) {
            busyPort.bind(new InetSocketAddress("127.0.0.1", 0));

            JMXServer server = new JMXServer(new JmxConfiguration(JmxConfiguration.ENABLED, Optional.of(Host.from("127.0.0.1", busyPort.getLocalPort()))),
                directoriesProvider(confDirectory));
            assertThatThrownBy(server::start)
                .isInstanceOf(RuntimeException.class);

            assertThat(System.getProperty("java.rmi.server.hostname")).isNull();

            // Nothing is left started: the same server starts once the port is free
            busyPort.close();
            jmxServer = server;
            server.start();
            try (JMXConnector connector = connect(confDirectory, busyPort.getLocalPort())) {
                assertThat(connector.getMBeanServerConnection().getMBeanCount()).isPositive();
            }
        } finally {
            if (previousValue != null) {
                System.setProperty("java.rmi.server.hostname", previousValue);
            }
        }
    }

    @Test
    void startAndStopShouldKeepAnRmiServerHostnameSetByTheOperator(@TempDir Path confDirectory) throws Exception {
        String previousValue = System.getProperty("java.rmi.server.hostname");
        System.setProperty("java.rmi.server.hostname", "127.0.0.1");
        try {
            startServer(confDirectory, freePort()).stop();

            assertThat(System.getProperty("java.rmi.server.hostname")).isEqualTo("127.0.0.1");
        } finally {
            if (previousValue == null) {
                System.clearProperty("java.rmi.server.hostname");
            } else {
                System.setProperty("java.rmi.server.hostname", previousValue);
            }
        }
    }

    @Test
    void createOwnerOnlyFileShouldCreateAFileReadableByItsOwnerOnly(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("jmxremote.password");

        JMXServer.createOwnerOnlyFile(file, "james-admin secret\n");

        assertThat(Files.getPosixFilePermissions(file))
            .containsOnly(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo("james-admin secret\n");
    }

    @Test
    void createOwnerOnlyFileShouldNotFollowASymbolicLink(@TempDir Path directory) throws Exception {
        Path target = Files.createFile(directory.resolve("target"));
        Path link = Files.createSymbolicLink(directory.resolve("jmxremote.password"), target);

        assertThatThrownBy(() -> JMXServer.createOwnerOnlyFile(link, "james-admin secret\n"))
            .isInstanceOf(FileAlreadyExistsException.class);
        assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEmpty();
    }
}
