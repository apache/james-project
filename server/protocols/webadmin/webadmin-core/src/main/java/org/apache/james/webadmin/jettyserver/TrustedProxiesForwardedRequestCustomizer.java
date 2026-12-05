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

package org.apache.james.webadmin.jettyserver;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Set;

import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.server.ForwardedRequestCustomizer;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Request;

import com.google.common.collect.ImmutableSet;

/**
 * Applies the Forwarded and X-Forwarded-* headers only to the requests received from one of the trusted proxies.
 */
public class TrustedProxiesForwardedRequestCustomizer implements HttpConfiguration.Customizer {
    private final Set<InetAddress> trustedProxies;
    private final ForwardedRequestCustomizer forwardedRequestCustomizer;

    public TrustedProxiesForwardedRequestCustomizer(Set<InetAddress> trustedProxies) {
        this.trustedProxies = ImmutableSet.copyOf(trustedProxies);
        this.forwardedRequestCustomizer = new ForwardedRequestCustomizer();
    }

    @Override
    public Request customize(Request request, HttpFields.Mutable responseHeaders) {
        if (isTrustedProxy(request.getConnectionMetaData().getRemoteSocketAddress())) {
            return forwardedRequestCustomizer.customize(request, responseHeaders);
        }
        return request;
    }

    private boolean isTrustedProxy(SocketAddress remoteAddress) {
        return remoteAddress instanceof InetSocketAddress inetSocketAddress
            && inetSocketAddress.getAddress() != null
            && trustedProxies.contains(inetSocketAddress.getAddress());
    }
}
