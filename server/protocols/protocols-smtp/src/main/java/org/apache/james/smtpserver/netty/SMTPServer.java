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
package org.apache.james.smtpserver.netty;

import static org.apache.james.protocols.netty.BasicChannelInboundHandler.CONNECTION_DATE;
import static org.apache.james.protocols.netty.BasicChannelInboundHandler.SESSION_ATTRIBUTE_KEY;
import static org.apache.james.smtpserver.netty.SMTPServer.AuthenticationAnnounceMode.ALWAYS;
import static org.apache.james.smtpserver.netty.SMTPServer.AuthenticationAnnounceMode.NEVER;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import jakarta.inject.Inject;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.core.ConnectionDescription;
import org.apache.james.core.ConnectionDescriptionSupplier;
import org.apache.james.core.Disconnector;
import org.apache.james.core.Username;
import org.apache.james.dnsservice.api.DNSService;
import org.apache.james.dnsservice.library.netmatcher.NetMatcher;
import org.apache.james.protocols.api.ProtocolSession;
import org.apache.james.protocols.api.ProtocolTransport;
import org.apache.james.protocols.api.sasl.SaslAuthenticator;
import org.apache.james.protocols.api.sasl.SaslMechanism;
import org.apache.james.protocols.lib.handler.HandlersPackage;
import org.apache.james.protocols.lib.netty.AbstractProtocolAsyncServer;
import org.apache.james.protocols.netty.AbstractChannelPipelineFactory;
import org.apache.james.protocols.netty.AllButStartTlsLineChannelHandlerFactory;
import org.apache.james.protocols.netty.ChannelHandlerFactory;
import org.apache.james.protocols.smtp.SMTPConfiguration;
import org.apache.james.protocols.smtp.SMTPErrorMessages;
import org.apache.james.protocols.smtp.SMTPProtocol;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.core.esmtp.AuthCmdHandler;
import org.apache.james.smtpserver.CoreCmdHandlerLoader;
import org.apache.james.smtpserver.ExtendedSMTPSession;
import org.apache.james.smtpserver.jmx.JMXHandlersLoader;
import org.apache.james.util.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;


/**
 * NIO SMTPServer which use Netty
 */
public class SMTPServer extends AbstractProtocolAsyncServer implements SMTPServerMBean, Disconnector, ConnectionDescriptionSupplier {
    private static final int MIN_LINE_LENGTH = 1000;
    private static final int MAX_LINE_LENGTH = 1024 * 1024;
    private static final Logger LOGGER = LoggerFactory.getLogger(SMTPServer.class);
    private SMTPProtocol transport;

    public enum AuthenticationAnnounceMode {
        NEVER,
        FOR_UNAUTHORIZED_ADDRESSES,
        ALWAYS;

        public static AuthenticationAnnounceMode parseFallback(String authRequiredString) {
            String sanitized = authRequiredString.trim().toLowerCase(Locale.US);
            if (sanitized.equals("true")) {
                return FOR_UNAUTHORIZED_ADDRESSES;
            } else if (sanitized.equals("announce")) {
                return ALWAYS;
            } else {
                return NEVER;
            }
        }

        public static AuthenticationAnnounceMode parse(String authRequiredString) {
            String sanitized = authRequiredString.trim().toLowerCase(Locale.US);
            switch (sanitized) {
                case "forunauthorizedaddresses":
                    return FOR_UNAUTHORIZED_ADDRESSES;
                case "always":
                    return ALWAYS;
                case "never":
                    return NEVER;
                default:
                    throw new RuntimeException("Unknown value for 'auth.announce': " + authRequiredString + ". Should be one of always, never, forUnauthorizedAddresses");
            }
        }
    }

    public static class AuthAnnouncementConfiguration {
        public static final boolean REQUIRE_SSL_DEFAULT = true;

        public static AuthAnnouncementConfiguration parse(HierarchicalConfiguration<ImmutableNode> configuration) throws ConfigurationException {
            return new AuthAnnouncementConfiguration(
                Optional.ofNullable(configuration.getString("auth.announce", null))
                    .map(AuthenticationAnnounceMode::parse)
                    .orElseGet(() -> fallbackAuthenticationAnnounceMode(configuration)),
                configuration.getBoolean("auth.requireSSL", REQUIRE_SSL_DEFAULT));
        }

        private static AuthenticationAnnounceMode fallbackAuthenticationAnnounceMode(HierarchicalConfiguration<ImmutableNode> configuration) {
            return AuthenticationAnnounceMode.parseFallback(configuration.getString("authRequired", "false"));
        }

        private final AuthenticationAnnounceMode authenticationAnnounceMode;
        private final boolean requireSSL;

        public AuthAnnouncementConfiguration(AuthenticationAnnounceMode authenticationAnnounceMode, boolean requireSSL) {
            this.authenticationAnnounceMode = authenticationAnnounceMode;
            this.requireSSL = requireSSL;
        }

        public AuthenticationAnnounceMode getAuthenticationAnnounceMode() {
            return authenticationAnnounceMode;
        }

    }

    /**
     * Whether authentication is required to use this SMTP server.
     */
    private AuthAnnouncementConfiguration authAnnouncementConfiguration;
    
    /**
     * Whether the server needs helo to be send first
     */
    private boolean heloEhloEnforcement = false;

    /**
     * SMTPGreeting to use
     */
    private String smtpGreeting = null;

    /**
     * This is a Network Matcher that should be configured to contain authorized
     * networks that bypass SMTP AUTH requirements.
     */
    private NetMatcher authorizedNetworks = null;

    /**
     * The maximum message size allowed by this SMTP server. The default value,
     * 0, means no limit.
     */
    private long maxMessageSize = 0;

    /**
     * The administrator supplied texts of the SMTP error responses.
     */
    private SMTPErrorMessages errorMessages = SMTPErrorMessages.DEFAULT;
    private int maxLineLength = AbstractChannelPipelineFactory.MAX_LINE_LENGTH;

    /**
     * The configuration data to be passed to the handler
     */
    private final SMTPConfiguration theConfigData = new SMTPHandlerConfigurationDataImpl();
    private final SmtpMetrics smtpMetrics;
    private final DefaultChannelGroup smtpChannelGroup;
    private Set<String> disabledFeatures = ImmutableSet.of();
    private ImmutableList<SaslMechanism> saslMechanisms = ImmutableList.of();
    private Optional<SaslAuthenticator> saslAuthenticator = Optional.empty();

    private boolean addressBracketsEnforcement = true;

    private SMTPConfiguration.SenderVerificationConfiguration senderVerificationConfiguration;

    private DNSService dns;
    private String authorizedAddresses;
    private ReverseDnsConfiguration reverseDnsConfiguration = ReverseDnsConfiguration.DEFAULT;
    private ClientHostNameResolver clientHostNameResolver;

    public SMTPServer(SmtpMetrics smtpMetrics) {
        this.smtpMetrics = smtpMetrics;
        this.smtpChannelGroup = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
    }

    public void setSaslMechanisms(ImmutableList<SaslMechanism> saslMechanisms) {
        this.saslMechanisms = saslMechanisms;
    }

    public void setSaslAuthenticator(Optional<SaslAuthenticator> saslAuthenticator) {
        this.saslAuthenticator = saslAuthenticator;
    }

    @Inject
    public void setDnsService(DNSService dns) {
        this.dns = dns;
    }
    
    @Override
    protected void preInit() throws Exception {
        super.preInit();
        clientHostNameResolver = new ClientHostNameResolver(dns, reverseDnsConfiguration);
        saslAuthenticator.ifPresent(authenticator -> getProtocolHandlerChain()
            .getHandlers(AuthCmdHandler.class)
            .forEach(handler -> handler.configureSaslMechanisms(saslMechanisms, authenticator)));
        if (authorizedAddresses != null) {
            java.util.StringTokenizer st = new java.util.StringTokenizer(authorizedAddresses, ", ", false);
            java.util.Collection<String> networks = new java.util.ArrayList<>();
            while (st.hasMoreTokens()) {
                String addr = st.nextToken();
                networks.add(addr);
            }
            authorizedNetworks = new NetMatcher(networks, dns);
            LOGGER.info("Authorized addresses: {}", authorizedNetworks);
        }
        transport = new SMTPProtocol(getProtocolHandlerChain(), theConfigData) {
            @Override
            public ProtocolSession newSession(ProtocolTransport transport) {
                return new ExtendedSMTPSession(theConfigData, transport);
            }
        };
    }

    @Override
    public void doConfigure(HierarchicalConfiguration<ImmutableNode> configuration) throws ConfigurationException {
        super.doConfigure(configuration);
        if (isEnabled()) {
            authAnnouncementConfiguration = AuthAnnouncementConfiguration.parse(configuration);

            authorizedAddresses = configuration.getString("authorizedAddresses", null);

            // get the message size limit from the conf file and multiply
            // by 1024, to put it in bytes
            maxMessageSize = Size.parse(configuration.getString("maxmessagesize", "0"), Size.Unit.K)
                .asBytes();
            if (maxMessageSize > 0) {
                LOGGER.info("The maximum allowed message size is {} bytes.", maxMessageSize);
            } else {
                LOGGER.info("No maximum message size is enforced for this server.");
            }

            errorMessages = SMTPErrorMessages.parse(configuration);

            maxLineLength = configuration.getInt("maxLineLength", AbstractChannelPipelineFactory.MAX_LINE_LENGTH);
            if (maxLineLength < MIN_LINE_LENGTH || maxLineLength > MAX_LINE_LENGTH) {
                throw new ConfigurationException(String.format("maxLineLength must be between %d and %d", MIN_LINE_LENGTH, MAX_LINE_LENGTH));
            }

            heloEhloEnforcement = configuration.getBoolean("heloEhloEnforcement", true);

            reverseDnsConfiguration = ReverseDnsConfiguration.parse(configuration);

            // get the smtpGreeting
            smtpGreeting = configuration.getString("smtpGreeting", null);

            addressBracketsEnforcement = configuration.getBoolean("addressBracketsEnforcement", true);

            senderVerificationConfiguration = new SMTPConfiguration.SenderVerificationConfiguration(
                SMTPConfiguration.SenderVerificationMode.parse(configuration.getString("verifyIdentity", "strict")),
                !configuration.getBoolean("auth.required", false));

            disabledFeatures = ImmutableSet.copyOf(configuration.getStringArray("disabledFeatures"));
        }
    }

    /**
     * Return the default port which will get used for this server if non is
     * specify in the configuration
     */
    @Override
    protected int getDefaultPort() {
        return 25;
    }

    @Override
    public String getServiceType() {
        return "SMTP Service";
    }

    /**
     * A class to provide SMTP handler configuration to the handlers
     */
    public class SMTPHandlerConfigurationDataImpl implements SMTPConfiguration {

        @Override
        public String getHelloName() {
            return SMTPServer.this.getHelloName();
        }

        @Override
        public long getMaxMessageSize() {
            return SMTPServer.this.maxMessageSize;
        }

        @Override
        public SMTPErrorMessages errorMessages() {
            return SMTPServer.this.errorMessages;
        }

        @Override
        public boolean isRelayingAllowed(String remoteIP) {
            if (authorizedNetworks != null) {
                return SMTPServer.this.authorizedNetworks.matchInetNetwork(remoteIP);
            }
            return false;
        }

        @Override
        public boolean useHeloEhloEnforcement() {
            return SMTPServer.this.heloEhloEnforcement;
        }

        @Override
        public boolean useAddressBracketsEnforcement() {
            return SMTPServer.this.addressBracketsEnforcement;
        }

        @Override
        public boolean isAuthAnnounced(String remoteIP, boolean tlsStarted) {
            if (authAnnouncementConfiguration.requireSSL && !tlsStarted) {
                return false;
            }
            if (authAnnouncementConfiguration.getAuthenticationAnnounceMode() == ALWAYS) {
                return true;
            }
            if (authAnnouncementConfiguration.getAuthenticationAnnounceMode() == NEVER) {
                return false;
            }
            return Optional.ofNullable(authorizedNetworks)
                .map(nets -> !nets.matchInetNetwork(remoteIP))
                .orElse(true);
        }

        public SenderVerificationConfiguration senderVerificationConfiguration() {
            return senderVerificationConfiguration;
        }

        @Override
        public String getGreeting() {
            return SMTPServer.this.smtpGreeting;
        }

        @Override
        public String getSoftwareName() {
            return "JAMES SMTP Server ";
        }

        @Override
        public Set<String> disabledFeatures() {
            return disabledFeatures;
        }
    }

    @Override
    public long getMaximalMessageSize() {
        return maxMessageSize;
    }

    @Override
    public boolean getAddressBracketsEnforcement() {
        return addressBracketsEnforcement;
    }

    @Override
    public boolean getHeloEhloEnforcement() {
        return heloEhloEnforcement;
    }
    
    @Override
    protected String getDefaultJMXName() {
        return "smtpserver";
    }

    @Override
    public void setMaximalMessageSize(long maxSize) {
        this.maxMessageSize = maxSize;
    }

    @Override
    public void setAddressBracketsEnforcement(boolean enforceAddressBrackets) {
        this.addressBracketsEnforcement = enforceAddressBrackets;
    }

    @Override
    public void setHeloEhloEnforcement(boolean enforceHeloEHlo) {
        this.heloEhloEnforcement = enforceHeloEHlo;
    }

    @Override
    public String getHeloName() {
        return theConfigData.getHelloName();
    }

    @Override
    protected ChannelInboundHandlerAdapter createCoreHandler() {
        return new SMTPChannelInboundHandler(transport, getEncryption(), proxyRequired, smtpMetrics, smtpChannelGroup, clientHostNameResolver);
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
        return new AllButStartTlsLineChannelHandlerFactory("starttls", maxLineLength);
    }

    public AuthenticationAnnounceMode getAuthRequired() {
        return authAnnouncementConfiguration.getAuthenticationAnnounceMode();
    }

    @Override
    public void disconnect(Predicate<Username> user) {
        smtpChannelGroup.stream()
            .filter(channel -> {
                if (channel.attr(SESSION_ATTRIBUTE_KEY).get() instanceof SMTPSession smtpSession) {
                    return Optional.ofNullable(smtpSession.getUsername()).map(user::test).orElse(false)
                        || authenticatedUser(smtpSession).map(user::test).orElse(false);
                }
                return false;
            })
            .forEach(channel -> channel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE));
    }

    @Override
    public Stream<ConnectionDescription> describeConnections() {
        return smtpChannelGroup.stream()
            .map(channel -> {
                Optional<ProtocolSession> pSession = Optional.ofNullable(channel.attr(SESSION_ATTRIBUTE_KEY).get())
                    .map(session -> (ProtocolSession) session);
                return new ConnectionDescription("SMTP",
                    jmxName,
                    Optional.ofNullable(channel.remoteAddress()).map(this::addressAsString),
                    Optional.ofNullable(channel.attr(CONNECTION_DATE)).flatMap(attribute -> Optional.ofNullable(attribute.get())),
                    channel.isActive(),
                    channel.isOpen(),
                    channel.isWritable(),
                    pSession.map(p -> p.getSSLSession().isPresent()).orElse(false),
                    pSession.flatMap(session -> Optional.ofNullable(session.getUsername())),
                    delegationInformation(pSession));
            });
    }

    private static Optional<Username> authenticatedUser(ProtocolSession session) {
        return session.getAttachment(AuthCmdHandler.AUTHENTICATED_USER, ProtocolSession.State.Connection);
    }

    private static Map<String, String> delegationInformation(Optional<ProtocolSession> session) {
        // Only for a session acting for another user, so that it is listed for the user who authenticated
        return session.flatMap(s -> authenticatedUser(s)
                .filter(authenticated -> !authenticated.equals(s.getUsername())))
            .map(authenticated -> ImmutableMap.of("loggedInUser", authenticated.asString()))
            .orElse(ImmutableMap.of());
    }

    private String addressAsString(SocketAddress socketAddress) {
        if (socketAddress instanceof InetSocketAddress address) {
            return address.getAddress().getHostAddress();
        }
        return socketAddress.toString();
    }
}
