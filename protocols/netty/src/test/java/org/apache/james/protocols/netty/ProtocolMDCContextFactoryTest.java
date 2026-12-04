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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.Closeable;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

import org.apache.james.protocols.api.Protocol;
import org.apache.james.util.MDCBuilder;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;

class ProtocolMDCContextFactoryTest {
    @Test
    void mdcContextShouldHoldTheRemoteIpWithoutResolvingItsName() throws Exception {
        InetSocketAddress remote = new InetSocketAddress(InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, 1}), 4242);
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter()) {
            @Override
            protected SocketAddress remoteAddress0() {
                return remote;
            }
        };
        ChannelHandlerContext ctx = channel.pipeline().firstContext();
        Protocol protocol = mock(Protocol.class);
        when(protocol.getName()).thenReturn("SMTP");

        try (Closeable mdc = ProtocolMDCContextFactory.mdcContext(protocol, ctx).build()) {
            assertThat(MDC.get(MDCBuilder.IP)).isEqualTo("192.0.2.1");
            assertThat(MDC.get(MDCBuilder.HOST)).isNull();
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
