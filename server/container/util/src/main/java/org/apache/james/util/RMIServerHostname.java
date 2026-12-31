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

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * The stubs of RMI objects advertise the host of java.rmi.server.hostname, or the local host name. As the JMX connector
 * only listens on its configured address, James sets this JVM wide property to it when starting the connector,
 * unless the operator already set it or the address is a wildcard one. The property is cleared on stop, but RMI
 * keeps advertising the last host it read for the rest of the JVM life.
 */
public class RMIServerHostname {
    private static final String RMI_SERVER_HOSTNAME_PROPERTY = "java.rmi.server.hostname";

    private static boolean isWildcardAddress(String hostName) {
        try {
            return InetAddress.getByName(hostName).isAnyLocalAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private boolean set = false;

    public void advertise(String hostName) {
        if (System.getProperty(RMI_SERVER_HOSTNAME_PROPERTY) == null && !isWildcardAddress(hostName)) {
            System.setProperty(RMI_SERVER_HOSTNAME_PROPERTY, hostName);
            set = true;
        }
    }

    public void restore() {
        if (set) {
            System.clearProperty(RMI_SERVER_HOSTNAME_PROPERTY);
            set = false;
        }
    }
}
