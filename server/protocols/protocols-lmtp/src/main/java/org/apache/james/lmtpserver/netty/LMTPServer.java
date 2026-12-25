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
package org.apache.james.lmtpserver.netty;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.dnsservice.api.DNSService;
import org.apache.james.lmtpserver.CoreCmdHandlerLoader;
import org.apache.james.lmtpserver.jmx.JMXHandlersLoader;
import org.apache.james.protocols.api.ProtocolSession;
import org.apache.james.protocols.api.ProtocolTransport;
import org.apache.james.protocols.lib.handler.HandlersPackage;
import org.apache.james.protocols.lib.netty.AbstractProtocolAsyncServer;
import org.apache.james.protocols.lmtp.LMTPConfiguration;
import org.apache.james.protocols.netty.AbstractChannelPipelineFactory;
import org.apache.james.protocols.netty.AllButStartTlsLineChannelHandlerFactory;
import org.apache.james.protocols.netty.ChannelHandlerFactory;
import org.apache.james.protocols.smtp.SMTPErrorMessages;
import org.apache.james.protocols.smtp.SMTPProtocol;
import org.apache.james.smtpserver.ExtendedSMTPSession;
import org.apache.james.smtpserver.netty.ClientHostNameResolver;
import org.apache.james.smtpserver.netty.ReverseDnsConfiguration;
import org.apache.james.smtpserver.netty.SMTPChannelInboundHandler;
import org.apache.james.util.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;

public class LMTPServer extends AbstractProtocolAsyncServer implements LMTPServerMBean {
    private static final Logger LOGGER = LoggerFactory.getLogger(LMTPServer.class);

    /**
     * The maximum message size allowed by this SMTP server. The default value,
     * 0, means no limit.
     */
    private long maxMessageSize = 0;

    /**
     * The administrator supplied texts of the error responses.
     */
    private SMTPErrorMessages errorMessages = SMTPErrorMessages.DEFAULT;
    private final LMTPConfigurationImpl lmtpConfig = new LMTPConfigurationImpl();
    private final LMTPMetricsImpl lmtpMetrics;
    private final ChannelGroup lmtpChannelGroup;
    private final DNSService dns;
    private String lmtpGreeting;
    private ReverseDnsConfiguration reverseDnsConfiguration = ReverseDnsConfiguration.DEFAULT;
    private ClientHostNameResolver clientHostNameResolver;

    public LMTPServer(LMTPMetricsImpl lmtpMetrics, DNSService dns) {
        this.lmtpMetrics = lmtpMetrics;
        this.dns = dns;
        this.lmtpChannelGroup = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    }

    @Override
    public int getDefaultPort() {
        return 24;
    }

    @Override
    public String getServiceType() {
        return "LMTP Service";
    }

    @Override
    protected void preInit() throws Exception {
        super.preInit();
        clientHostNameResolver = new ClientHostNameResolver(dns, reverseDnsConfiguration);
    }

    @Override
    public void doConfigure(HierarchicalConfiguration<ImmutableNode> configuration) throws ConfigurationException {
        super.doConfigure(configuration);
        if (isEnabled()) {

            maxMessageSize = parseMaxMessageSize(configuration);
            if (maxMessageSize > 0) {
                LOGGER.info("The maximum allowed message size is {} bytes.", maxMessageSize);
            } else {
                LOGGER.info("No maximum message size is enforced for this server.");
            }

            errorMessages = SMTPErrorMessages.parse(configuration);

            // get the lmtpGreeting
            lmtpGreeting = configuration.getString("lmtpGreeting", null);

            reverseDnsConfiguration = ReverseDnsConfiguration.parse(configuration);
        }
    }

    /**
     * In kibibytes unless a unit is given, eg 50M.
     */
    static long parseMaxMessageSize(HierarchicalConfiguration<ImmutableNode> configuration) {
        return Size.parse(configuration.getString("maxmessagesize", "0"), Size.Unit.K).asBytes();
    }

    /**
     * A class to provide SMTP handler configuration to the handlers
     */
    public class LMTPConfigurationImpl extends LMTPConfiguration {

        protected LMTPConfigurationImpl() {
            super("JAMES Protocols Server");
        }

        @Override
        public SenderVerificationConfiguration senderVerificationConfiguration() {
            boolean allowUnauthenticatedSender = true;
            return new SenderVerificationConfiguration(SenderVerificationMode.DISABLED, allowUnauthenticatedSender);
        }

        @Override
        public String getHelloName() {
            return LMTPServer.this.getHelloName();
        }

        @Override
        public long getMaxMessageSize() {
            return LMTPServer.this.maxMessageSize;
        }

        @Override
        public SMTPErrorMessages errorMessages() {
            return LMTPServer.this.errorMessages;
        }

        public String getSMTPGreeting() {
            return LMTPServer.this.lmtpGreeting;
        }
    }

    @Override
    public long getMaximalMessageSize() {
        return lmtpConfig.getMaxMessageSize();
    }

    @Override
    protected String getDefaultJMXName() {
        return "lmtpserver";
    }

    @Override
    public void setMaximalMessageSize(long maxSize) {
        maxMessageSize = maxSize;
    }

    @Override
    public String getHeloName() {
        return lmtpConfig.getHelloName();
    }

    @Override
    protected ChannelInboundHandlerAdapter createCoreHandler() {
        SMTPProtocol transport = new SMTPProtocol(getProtocolHandlerChain(), lmtpConfig) {
            @Override
            public ProtocolSession newSession(ProtocolTransport transport) {
                return new ExtendedSMTPSession(lmtpConfig, transport);
            }
        };
        return new SMTPChannelInboundHandler(transport, getEncryption(), proxyRequired, lmtpMetrics, lmtpChannelGroup, clientHostNameResolver);
    }

    @Override
    protected Class<? extends HandlersPackage> getCoreHandlersPackage() {
        return CoreCmdHandlerLoader.class;
    }

    @Override
    protected Class<? extends HandlersPackage> getJMXHandlersPackage() {
        return JMXHandlersLoader.class;
    }

    @Override
    protected ChannelHandlerFactory createFrameHandlerFactory() {
        return new AllButStartTlsLineChannelHandlerFactory("starttls", AbstractChannelPipelineFactory.MAX_LINE_LENGTH);
    }

}
