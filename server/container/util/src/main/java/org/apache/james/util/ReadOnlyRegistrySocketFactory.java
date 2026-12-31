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
package org.apache.james.util;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.rmi.server.RMISocketFactory;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import com.google.common.annotations.VisibleForTesting;

/**
 * Server sockets of the RMI registry advertising the JMX connector.
 *
 * The JDK registry only lets clients connecting from a local address bind, rebind or unbind entries.
 * Connections accepted by these server sockets report no origin address: the registry thus refuses
 * bind, rebind and unbind to every client, while lookup and list keep working. The connector entry bound
 * by James itself (an in-JVM call) can not be replaced from outside.
 */
public class ReadOnlyRegistrySocketFactory extends RMISocketFactory {
    private static class UnknownOriginSocket extends Socket {
        private final Set<Socket> openSockets;

        UnknownOriginSocket(Set<Socket> openSockets) {
            this.openSockets = openSockets;
        }

        @Override
        public synchronized void close() throws IOException {
            try {
                super.close();
            } finally {
                openSockets.remove(this);
            }
        }

        @Override
        public InetAddress getInetAddress() {
            if (!isConnected()) {
                return null;
            }
            return new InetSocketAddress(0).getAddress();
        }
    }

    private static class UnknownOriginServerSocket extends ServerSocket {
        private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();

        UnknownOriginServerSocket() throws IOException {
            super();
        }

        /**
         * Also closes the accepted connections: clients pooling them would otherwise keep reaching the closed registry.
         */
        @Override
        public void close() throws IOException {
            super.close();
            for (Socket socket : openSockets) {
                socket.close();
            }
        }

        @Override
        public Socket accept() throws IOException {
            if (isClosed()) {
                throw new SocketException("Socket is closed");
            }
            if (!isBound()) {
                throw new SocketException("Socket is not bound yet");
            }
            Socket socket = new UnknownOriginSocket(openSockets);
            implAccept(socket);
            openSockets.add(socket);
            if (socket.isClosed()) {
                openSockets.remove(socket);
            } else if (isClosed()) {
                // Accepted while the server socket was closing: close() may not have seen it
                socket.close();
            }
            return socket;
        }
    }

    private final String address;
    private final List<ServerSocket> sockets = new CopyOnWriteArrayList<>();

    public ReadOnlyRegistrySocketFactory(String address) {
        this.address = address;
    }

    @Override
    public ServerSocket createServerSocket(int port) throws IOException {
        ServerSocket socket = new UnknownOriginServerSocket();
        socket.bind(new InetSocketAddress(address, port));
        sockets.add(socket);
        return socket;
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return new Socket(host, port);
    }

    public List<ServerSocket> getSockets() {
        return sockets;
    }

    @VisibleForTesting
    int openConnectionCount() {
        return sockets.stream()
            .mapToInt(socket -> ((UnknownOriginServerSocket) socket).openSockets.size())
            .sum();
    }
}
