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

package org.apache.james.mpt.mcp;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;

import javax.net.ssl.SSLSocketFactory;

import org.junit.jupiter.api.Test;

class SocketSessionTest {
    @Test
    void stoppedSessionShouldNotConnect() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            SocketSession session = new SocketSession(0, Target.parse("fake", "imap://127.0.0.1:" + serverSocket.getLocalPort()),
                (SSLSocketFactory) SSLSocketFactory.getDefault(), false, Duration.ofSeconds(2), Duration.ofSeconds(2),
                new Transcript(100));

            session.stop();

            assertThatThrownBy(session::start).isInstanceOf(IOException.class);
            serverSocket.setSoTimeout(200);
            assertThatThrownBy(serverSocket::accept).isInstanceOf(IOException.class);
        }
    }
}
