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
package org.apache.james.protocols.netty;

import java.net.InetSocketAddress;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;

/**
 * {@link ChannelInboundHandlerAdapter} which limit connections per IP
 * 
 * This handler must be used as singleton when adding it to the {@link ChannelPipeline} to work correctly
 *
 */
@ChannelHandler.Sharable
public class ConnectionPerIpLimitUpstreamHandler extends ChannelInboundHandlerAdapter {
    public static Optional<ConnectionPerIpLimitUpstreamHandler> forCount(int connPerIP) {
        if (connPerIP > 0) {
            return Optional.of(new ConnectionPerIpLimitUpstreamHandler(connPerIP));
        }
        return Optional.empty();
    }

    // Only the IPs having open connections: an IP is removed with its last connection
    private final ConcurrentMap<String, Integer> connections = new ConcurrentHashMap<>();
    private final int maxConnectionsPerIp;
    
    private ConnectionPerIpLimitUpstreamHandler(int maxConnectionsPerIp) {
        Preconditions.checkArgument(maxConnectionsPerIp > 0);
        this.maxConnectionsPerIp = maxConnectionsPerIp;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        InetSocketAddress remoteAddress = (InetSocketAddress) ctx.channel().remoteAddress();
        String remoteIp = remoteAddress.getAddress().getHostAddress();

        int count = connections.merge(remoteIp, 1, Integer::sum);
        if (count > maxConnectionsPerIp) {
            ctx.channel().close();
        }
        
        super.channelActive(ctx);
    }
    
    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (maxConnectionsPerIp > 0) {
            InetSocketAddress remoteAddress = (InetSocketAddress) ctx.channel().remoteAddress();
            String remoteIp = remoteAddress.getAddress().getHostAddress();
            
            connections.computeIfPresent(remoteIp, (ip, count) -> count > 1 ? count - 1 : null);
        }
        super.channelInactive(ctx);
    }

    @VisibleForTesting
    int trackedIpCount() {
        return connections.size();
    }
}
