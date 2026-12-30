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
package org.apache.james.container.spring.rmi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.rmi.Remote;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.management.InstanceAlreadyExistsException;
import javax.management.MBeanServer;
import javax.management.MBeanServerFactory;
import javax.management.ObjectName;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JmxConnectorTest {
    private static final String ADDRESS = "127.0.0.1";
    private static final String OTHER_LOCAL_ADDRESS = "127.0.0.2";
    private static final String OBJECT_NAME = "connector:name=rmi";

    @TempDir
    Path conf;

    private int port;
    private MBeanServer mBeanServer;
    private JmxConnector testee;

    @BeforeEach
    void setUp() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        mBeanServer = MBeanServerFactory.newMBeanServer();
        testee = new JmxConnector(ADDRESS, port, OBJECT_NAME, Map.of(
            "jmx.remote.x.password.file", ownerOnlyFile("jmxremote.password", "james-admin secret\n"),
            "jmx.remote.x.access.file", ownerOnlyFile("jmxremote.access", "james-admin readwrite\n"),
            "jmx.remote.rmi.server.credentials.filter.pattern", "java.lang.String;!*"), mBeanServer);
    }

    @AfterEach
    void tearDown() throws Exception {
        testee.destroy();
    }

    @Test
    void clientsShouldConnectWithTheirCredentials() throws Exception {
        try (JMXConnector connector = connect("secret")) {
            assertThat(connector.getMBeanServerConnection().isRegistered(new ObjectName(OBJECT_NAME))).isTrue();
        }
    }

    @Test
    void clientsShouldNotConnectWithWrongCredentials() {
        assertThatThrownBy(() -> connect("wrong")).isInstanceOf(SecurityException.class);
    }

    @Test
    void clientsShouldNotChangeTheRegistry() throws Exception {
        Registry registry = LocateRegistry.getRegistry(ADDRESS, port);
        Remote entry = registry.lookup("jmxrmi");

        assertThatThrownBy(() -> registry.rebind("jmxrmi", entry)).hasRootCauseInstanceOf(java.rmi.AccessException.class);
        assertThatThrownBy(() -> registry.bind("other", entry)).hasRootCauseInstanceOf(java.rmi.AccessException.class);
        assertThatThrownBy(() -> registry.unbind("jmxrmi")).hasRootCauseInstanceOf(java.rmi.AccessException.class);
        assertThat(registry.list()).containsExactly("jmxrmi");
    }

    @Test
    void destroyShouldReleaseThePort() throws Exception {
        testee.destroy();

        assertThatCode(() -> new ServerSocket(port).close()).doesNotThrowAnyException();
        assertThat(mBeanServer.isRegistered(new ObjectName(OBJECT_NAME))).isFalse();
    }

    @Test
    void theConnectorShouldOnlyListenOnItsAddressAndAdvertiseIt() throws Exception {
        Matcher endpoint = Pattern.compile("endpoint:\\[([^:\\]]+):(\\d+)").matcher(LocateRegistry.getRegistry(ADDRESS, port).lookup("jmxrmi").toString());
        assertThat(endpoint.find()).isTrue();
        int connectorPort = Integer.parseInt(endpoint.group(2));

        assertThat(endpoint.group(1)).isEqualTo(ADDRESS);
        assertThatCode(() -> new Socket(ADDRESS, connectorPort).close()).doesNotThrowAnyException();
        assertThatThrownBy(() -> new Socket(OTHER_LOCAL_ADDRESS, connectorPort).close()).isInstanceOf(ConnectException.class);
    }

    @Test
    void aConnectorThatCanNotRegisterShouldLeaveTheRegisteredOne() throws Exception {
        assertThatThrownBy(() -> new JmxConnector(ADDRESS, 0, OBJECT_NAME, Map.of(), mBeanServer))
            .isInstanceOf(InstanceAlreadyExistsException.class);

        assertThat(mBeanServer.isRegistered(new ObjectName(OBJECT_NAME))).isTrue();
    }

    @Test
    void aFailedReleaseShouldNotPreventTheNextOnes() {
        AtomicBoolean released = new AtomicBoolean(false);
        IOException first = new IOException("first");
        IOException second = new IOException("second");

        assertThatThrownBy(() -> JmxConnector.releaseAll(List.of(
                () -> {
                    throw first;
                },
                () -> {
                    throw second;
                },
                () -> released.set(true))))
            .isSameAs(first)
            .hasSuppressedException(second);
        assertThat(released).isTrue();
    }

    private JMXConnector connect(String password) throws Exception {
        return JMXConnectorFactory.connect(new JMXServiceURL("service:jmx:rmi:///jndi/rmi://" + ADDRESS + ":" + port + "/jmxrmi"),
            Map.of(JMXConnector.CREDENTIALS, new String[] {"james-admin", password}));
    }

    private String ownerOnlyFile(String name, String content) throws Exception {
        Path file = Files.createFile(conf.resolve(name), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        return Files.writeString(file, content).toString();
    }
}
