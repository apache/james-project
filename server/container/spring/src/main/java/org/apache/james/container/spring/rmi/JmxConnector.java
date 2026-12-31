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

import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.UnicastRemoteObject;
import java.util.List;
import java.util.Map;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXServiceURL;
import javax.management.remote.rmi.RMIConnectorServer;
import javax.management.remote.rmi.RMIJRMPServerImpl;

import org.apache.james.util.RMIServerHostname;
import org.apache.james.util.ReadOnlyRegistrySocketFactory;
import org.apache.james.util.RestrictingRMISocketFactory;
import org.springframework.beans.factory.DisposableBean;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;

/**
 * JMX connector, along with the RMI registry advertising it. Only James itself binds the registry: clients can look the
 * connector up, not replace it.
 */
public class JmxConnector implements DisposableBean {
    private static final String REGISTRY_ENTRY = "jmxrmi";
    private static final int ANONYMOUS_PORT = 0;

    private final MBeanServer mBeanServer;
    private final ObjectName objectName;
    private final RestrictingRMISocketFactory connectorSocketFactory;
    private final ReadOnlyRegistrySocketFactory registrySocketFactory;
    private final RMIServerHostname rmiServerHostname;
    private final JMXConnectorServer connectorServer;
    private Registry registry;

    public JmxConnector(String address, int port, String objectName, Map<String, Object> environment, MBeanServer mBeanServer) throws Exception {
        this.mBeanServer = mBeanServer;
        this.objectName = new ObjectName(objectName);
        this.connectorSocketFactory = new RestrictingRMISocketFactory(address);
        this.registrySocketFactory = new ReadOnlyRegistrySocketFactory(address);
        this.rmiServerHostname = new RMIServerHostname();

        RMIJRMPServerImpl rmiServer = new RMIJRMPServerImpl(ANONYMOUS_PORT, null, connectorSocketFactory, environment);
        this.connectorServer = new RMIConnectorServer(new JMXServiceURL("service:jmx:rmi://" + address), environment, rmiServer, mBeanServer);
        // Nothing to release when it fails: the name is then the one of another MBean
        mBeanServer.registerMBean(connectorServer, this.objectName);
        try {
            // The connector objects only listen on the configured address, which their stubs thus need to advertise
            rmiServerHostname.advertise(address);
            connectorServer.start();
            registry = LocateRegistry.createRegistry(port, null, registrySocketFactory);
            registry.bind(REGISTRY_ENTRY, rmiServer.toStub());
        } catch (Exception e) {
            try {
                destroy();
            } catch (Exception releaseError) {
                e.addSuppressed(releaseError);
            }
            throw e;
        }
    }

    @Override
    public void destroy() throws Exception {
        ImmutableList.Builder<AutoCloseable> releases = ImmutableList.builder();
        if (registry != null) {
            Registry exported = registry;
            registry = null;
            releases.add(() -> UnicastRemoteObject.unexportObject(exported, true));
        }
        releases.addAll(registrySocketFactory.getSockets());
        releases.add(connectorServer::stop);
        releases.addAll(connectorSocketFactory.getSockets());
        releases.add(() -> {
            if (mBeanServer.isRegistered(objectName)) {
                mBeanServer.unregisterMBean(objectName);
            }
        });
        releases.add(rmiServerHostname::restore);
        releaseAll(releases.build());
    }

    /**
     * A release that fails does not prevent the next ones
     */
    @VisibleForTesting
    static void releaseAll(List<AutoCloseable> releases) throws Exception {
        Exception failure = null;
        for (AutoCloseable release : releases) {
            try {
                release.close();
            } catch (Exception e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
