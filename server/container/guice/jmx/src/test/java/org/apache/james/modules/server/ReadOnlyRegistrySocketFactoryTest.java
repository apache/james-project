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

import java.net.ServerSocket;
import java.net.Socket;

import org.junit.jupiter.api.Test;

class ReadOnlyRegistrySocketFactoryTest {
    @Test
    void closedConnectionsShouldNotBeRetained() throws Exception {
        ReadOnlyRegistrySocketFactory factory = new ReadOnlyRegistrySocketFactory("127.0.0.1");
        try (ServerSocket serverSocket = factory.createServerSocket(0)) {
            for (int i = 0; i < 3; i++) {
                try (Socket client = new Socket("127.0.0.1", serverSocket.getLocalPort());
                     Socket accepted = serverSocket.accept()) {
                    assertThat(factory.openConnectionCount()).isOne();
                }
            }

            assertThat(factory.openConnectionCount()).isZero();
        }
    }

    @Test
    void closingTheServerSocketShouldCloseItsOpenConnections() throws Exception {
        ReadOnlyRegistrySocketFactory factory = new ReadOnlyRegistrySocketFactory("127.0.0.1");
        ServerSocket serverSocket = factory.createServerSocket(0);
        try (Socket client = new Socket("127.0.0.1", serverSocket.getLocalPort())) {
            Socket accepted = serverSocket.accept();

            serverSocket.close();

            assertThat(accepted.isClosed()).isTrue();
            assertThat(factory.openConnectionCount()).isZero();
        }
    }

    @Test
    void acceptedConnectionsShouldReportNoOrigin() throws Exception {
        ReadOnlyRegistrySocketFactory factory = new ReadOnlyRegistrySocketFactory("127.0.0.1");
        try (ServerSocket serverSocket = factory.createServerSocket(0);
             Socket client = new Socket("127.0.0.1", serverSocket.getLocalPort());
             Socket accepted = serverSocket.accept()) {
            assertThat(accepted.getInetAddress().isAnyLocalAddress()).isTrue();
        }
    }
}
