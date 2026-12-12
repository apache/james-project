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

package org.apache.james.transport.mailets.remote.delivery;

import static org.eclipse.angus.mail.smtp.SMTPMessage.NOTIFY_DELAY;
import static org.eclipse.angus.mail.smtp.SMTPMessage.NOTIFY_FAILURE;
import static org.eclipse.angus.mail.smtp.SMTPMessage.NOTIFY_NEVER;
import static org.eclipse.angus.mail.smtp.SMTPMessage.NOTIFY_SUCCESS;
import static org.eclipse.angus.mail.smtp.SMTPMessage.RETURN_FULL;
import static org.eclipse.angus.mail.smtp.SMTPMessage.RETURN_HDRS;

import java.io.IOException;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

import javax.net.ssl.SSLSocketFactory;

import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import org.apache.commons.lang3.NotImplementedException;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.pool2.BasePooledObjectFactory;
import org.apache.commons.pool2.ObjectPool;
import org.apache.commons.pool2.PooledObject;
import org.apache.commons.pool2.impl.DefaultPooledObject;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.apache.james.core.MailAddress;
import org.apache.james.util.lambdas.Throwing;
import org.apache.mailet.AttributeName;
import org.apache.mailet.DsnParameters;
import org.apache.mailet.HostAddress;
import org.apache.mailet.Mail;
import org.apache.mailet.MailetContext;
import org.apache.mailet.base.Converter7Bit;
import org.eclipse.angus.mail.smtp.SMTPMessage;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableListMultimap;

@SuppressWarnings("deprecation")
public class MailDelivrerToHost {
    private static final Logger LOGGER = LoggerFactory.getLogger(MailDelivrerToHost.class);
    public static final String BIT_MIME_8 = "8BITMIME";
    public static final String REQUIRE_TLS = "REQUIRETLS";
    // Validates the certificate chain against the JVM trust store
    @VisibleForTesting
    static final SSLSocketFactory VALIDATING_SOCKET_FACTORY = (SSLSocketFactory) SSLSocketFactory.getDefault();
    public static final String STARTTLS = "STARTTLS";
    public static final String SMTPUTF8 = "SMTPUTF8";
    public static final String MT_PRIORITY = "MT-PRIORITY";
    public static final String MAIL_PRIORITY_ATTRIBUTE_NAME = "MAIL_PRIORITY";
    private static final String SMTPS_SSL_TRUST = "mail.smtps.ssl.trust";
    // Once STARTTLS succeeded, the server no longer announces STARTTLS (RFC 3207): REQUIRETLS mail only reaches a
    // server announcing REQUIRETLS
    private static final List<String> supportedSmtpExtensionsList = List.of(MT_PRIORITY, STARTTLS, REQUIRE_TLS);
    private static final List<String> supportedMailAttributesList = List.of(MAIL_PRIORITY_ATTRIBUTE_NAME, REQUIRE_TLS);

    private final RemoteDeliveryConfiguration configuration;
    private final Converter7Bit converter7Bit;
    private final ObjectPool<Session> smtpSessionPool;
    private final ObjectPool<Session> smtpsSessionPool;
    // Left out of the SMTPS sessions and set again for each delivery, see requireValidatedTls
    private final Optional<String> smtpsTrustedHosts;

    public MailDelivrerToHost(RemoteDeliveryConfiguration remoteDeliveryConfiguration, MailetContext mailetContext) {
        this.configuration = remoteDeliveryConfiguration;
        this.converter7Bit = new Converter7Bit(mailetContext);
        if (configuration.isSSLEnable()) {
            Properties smtpsProperties = configuration.createFinalJavaxPropertiesWithSSL();
            this.smtpsTrustedHosts = Optional.ofNullable(smtpsProperties.getProperty(SMTPS_SSL_TRUST));
            smtpsProperties.remove(SMTPS_SSL_TRUST);
            this.smtpSessionPool = createSessionPool(configuration.createFinalJavaxProperties());
            this.smtpsSessionPool = createSessionPool(smtpsProperties);
        } else {
            this.smtpsTrustedHosts = Optional.empty();
            this.smtpSessionPool = createSessionPool(configuration.createFinalJavaxProperties());
            this.smtpsSessionPool = smtpSessionPool;
        }
    }

    private ObjectPool<Session> createSessionPool(Properties defaultConfiguration) {
        GenericObjectPoolConfig<Session> poolConfig = new GenericObjectPoolConfig<>();
        poolConfig.setMaxTotal(-1); // unbounded pool, scales to match peak delivery thread concurrency
        poolConfig.setJmxEnabled(false);
        return new GenericObjectPool<>(new BasePooledObjectFactory<>() {
            @Override
            public Session create() {
                // Since we modify session properties per delivery, each session must have its own properties
                return Session.getInstance(new Properties(defaultConfiguration));
            }

            @Override
            public PooledObject<Session> wrap(Session session) {
                return new DefaultPooledObject<>(session);
            }

            @Override
            public void passivateObject(PooledObject<Session> p) {
                p.getObject().getProperties().clear(); // reset to default configuration
            }
        }, poolConfig);
    }

    public ExecutionResult tryDeliveryToHost(Mail mail, Collection<InternetAddress> addr, HostAddress outgoingMailServer) throws MessagingException {
        Session session = selectSession(outgoingMailServer);
        Properties props = getPropertiesForMail(mail, session);
        LOGGER.debug("Attempting delivery of {} with messageId {} to host {} at {} from {}",
                mail.getName(), getMessageId(mail), outgoingMailServer.getHostName(),
                outgoingMailServer.getHost(), props.get(inContext(session, "mail.smtp.from")));

        // Many of these properties are only in later JavaMail versions
        // "mail.smtp.ehlo"           //default true
        // "mail.smtp.auth"           //default false
        // "mail.smtp.dsn.ret"        //default to nothing... appended as RET= after MAIL FROM line.
        // "mail.smtp.dsn.notify"     //default to nothing... appended as NOTIFY= after RCPT TO line.

        // Angus reads mail.mime.allowutf8 in the SMTPTransport constructor, so it
        // has to be decided here -- before the transport exists, hence before we
        // can know whether the remote advertises SMTPUTF8. The envelope alone
        // tells us whether UTF-8 could ever be needed, and that is enough: Angus
        // only emits the SMTPUTF8 keyword on MAIL FROM when the remote also
        // advertises it, and SmtpUtf8Strategy below still decides the downgrade.
        // Left alone for the ASCII envelopes that make up the bulk of the
        // traffic, so they neither change behaviour nor trip Angus' "allowutf8
        // set but server doesn't advertise SMTPUTF8" log line. The pool clears
        // the property again when the session is passivated.
        if (SmtpUtf8Strategy.envelopeNeedsUtf8(mail.getMaybeSender(), addr)) {
            props.put("mail.mime.allowutf8", "true");
        }

        boolean connectByServerName = false;
        if (requiresTls(mail)) {
            connectByServerName = requireValidatedTls(props, session, outgoingMailServer);
        } else {
            restoreSmtpsTrustedHosts(props, session);
        }

        SMTPTransport transport = null;
        try {
            transport = (SMTPTransport) session.getTransport(outgoingMailServer);
            transport.setLocalHost(props.getProperty(inContext(session, "mail.smtp.localhost"), configuration.getHeloNameProvider().getHeloName()));
            connect(outgoingMailServer, transport, connectByServerName);
            if (requireTlsNotSatisfied(mail, transport)) {
                return ExecutionResult.permanentFailure(new SendFailedException("Mail delivery failed; REQUIRETLS mail needs a TLS connection to a server supporting REQUIRETLS"));
            }
            // We assume all MXes for a given destination domain advertise
            // the same set of SMTP extensions; this decision is made once,
            // on the first MX we reach, and we do not fall back to another
            // MX hoping it might have different capabilities.
            SmtpUtf8Strategy.Action utf8Action = SmtpUtf8Strategy.pick(
                mail.getMaybeSender(), addr, transport.supportsExtension(SMTPUTF8));
            if (utf8Action == SmtpUtf8Strategy.Action.CANNOT_DOWNGRADE) {
                return ExecutionResult.permanentFailure(new SendFailedException(
                    "Remote server does not advertise SMTPUTF8 but the envelope "
                        + "contains a non-ASCII local part that cannot be downgraded"));
            }
            if (utf8Action == SmtpUtf8Strategy.Action.DOWNGRADE_DOMAINS) {
                addr = toAceDomains(addr);
                props.put(inContext(session, "mail.smtp.from"),
                    SmtpUtf8Strategy.aceAddressString(mail.getMaybeSender().asString()));
            }
            if (mail.dsnParameters().isPresent()) {
                sendDSNAwareEmail(mail, transport, addr);
            } else if (extensionsSupported(transport)) {
                SMTPMessage smtpMessage = new SMTPMessage(adaptToTransport(mail.getMessage(), transport));
                transport.sendMessage(toSmtpMessageWithExtensions(mail, smtpMessage, transport), addr.toArray(InternetAddress[]::new));
            } else {
                transport.sendMessage(adaptToTransport(mail.getMessage(), transport), addr.toArray(InternetAddress[]::new));
            }
            LOGGER.info("Mail ({}) with messageId {} sent successfully to {} at {} from {} for {}",
                    mail.getName(), getMessageId(mail), outgoingMailServer.getHostName(),
                    outgoingMailServer.getHost(), props.get(inContext(session, "mail.smtp.from")), mail.getRecipients());
        } finally {
            closeTransport(mail, outgoingMailServer, transport);
            releaseSession(outgoingMailServer, session);
        }
        return ExecutionResult.success();
    }

    private String getMessageId(Mail mail) {
        try {
            return mail.getMessage().getMessageID();
        } catch (MessagingException e) {
            LOGGER.debug("failed to extract messageId from message {}", mail.getName(), e);
            return null;
        }
    }

    private Session selectSession(HostAddress host) throws MessagingException {
        try {
            if (host.getProtocol().equalsIgnoreCase("smtps")) {
                return smtpsSessionPool.borrowObject();
            } else {
                return smtpSessionPool.borrowObject();
            }
        } catch (Exception e) {
            throw new MessagingException("could not create SMTP session for mail delivery", e);
        }
    }

    private void releaseSession(HostAddress host, Session session) {
        try {
            if (host.getProtocol().equalsIgnoreCase("smtps")) {
                smtpsSessionPool.returnObject(session);
            } else {
                smtpSessionPool.returnObject(session);
            }
        } catch (Exception e) {
            LOGGER.warn("Warning: failed to release SMTP session after mail delivery", e);
        }
    }

    private boolean isSmtps(Session session) {
        return "true".equals(session.getProperties().getProperty("mail.smtps.ssl.enable"));
    }

    private String inContext(Session session, String name) {
        if (isSmtps(session)) {
            return name.replace("smtp", "smtps");
        } else {
            return name;
        }
    }

    private void sendDSNAwareEmail(Mail mail, SMTPTransport transport, Collection<InternetAddress> addresses) {
        addresses.stream()
                .map(address -> Pair.of(
                        mail.dsnParameters()
                                .flatMap(Throwing.<DsnParameters, Optional<DsnParameters.RecipientDsnParameters>>function(
                                                dsn -> Optional.ofNullable(dsn.getRcptParameters().get(new MailAddress(address.toString()))))
                                        .orReturn(Optional.empty()))
                                .flatMap(DsnParameters.RecipientDsnParameters::getNotifyParameter)
                                .map(this::toJavaxNotify),
                        address))
                .collect(ImmutableListMultimap.toImmutableListMultimap(
                        Pair::getKey,
                        Pair::getValue))
                .asMap()
                .forEach(Throwing.<Optional<Integer>, Collection<InternetAddress>>biConsumer((maybeNotify, recipients) -> {
                    SMTPMessage smtpMessage = asSmtpMessage(mail, transport);
                    maybeNotify.ifPresent(smtpMessage::setNotifyOptions);
                    transport.sendMessage(smtpMessage, recipients.toArray(InternetAddress[]::new));
                }).sneakyThrow());
    }

    private SMTPMessage asSmtpMessage(Mail mail, SMTPTransport transport) throws MessagingException {
        SMTPMessage smtpMessage = new SMTPMessage(adaptToTransport(mail.getMessage(), transport));
        mail.dsnParameters().flatMap(DsnParameters::getRetParameter)
                .map(this::toJavaxRet)
                .ifPresent(smtpMessage::setReturnOption);
        mail.dsnParameters().flatMap(DsnParameters::getEnvIdParameter)
                .ifPresent(envId -> {
                    if (transport.supportsExtension("DSN")) {
                        smtpMessage.setMailExtension("ENVID=" + envId.asString());
                    }
                });

        if (extensionsSupported(transport)) {
            return toSmtpMessageWithExtensions(mail, smtpMessage, transport);
        }
        return smtpMessage;
    }

    private static boolean extensionsSupported(SMTPTransport transport) {
        return supportedSmtpExtensionsList.stream().anyMatch(transport::supportsExtension);
    }

    private static Collection<InternetAddress> toAceDomains(Collection<InternetAddress> addr) throws MessagingException {
        Collection<InternetAddress> out = new java.util.ArrayList<>(addr.size());
        for (InternetAddress a : addr) {
            out.add(SmtpUtf8Strategy.toAceDomain(a));
        }
        return out;
    }

    /**
     * RFC 8689 section 4.2.1: the connection is actually secured by TLS, and the server announces REQUIRETLS.
     */
    @VisibleForTesting
    static boolean requireTlsNotSatisfied(Mail mail, SMTPTransport transport) {
        return requiresTls(mail) && !(transport.isSSL() && transport.supportsExtension(REQUIRE_TLS));
    }

    private static boolean requiresTls(Mail mail) {
        return mail.attributesMap().containsKey(AttributeName.of(REQUIRE_TLS)) && isRequireTlsAttribute(mail);
    }

    private static boolean isRequireTlsAttribute(Mail mail) {
        return mail.attributesMap().get(AttributeName.of(REQUIRE_TLS)).getValue().value().equals(Boolean.TRUE);
    }

    private SMTPMessage toSmtpMessageWithExtensions(Mail mail, SMTPMessage smtpMessage, SMTPTransport transport) {
        mail.attributesMap().forEach((attributeName, attribute) -> {
            if (supportedMailAttributesList.contains(attributeName.asString())) {
                String existingMessageExtensions = Optional.ofNullable(smtpMessage.getMailExtension())
                    .map(extension -> " " + extension)
                    .orElse("");
                switch (attributeName.asString()) {
                    case MAIL_PRIORITY_ATTRIBUTE_NAME -> {
                        // Only a server announcing MT-PRIORITY accepts the parameter (RFC 6710)
                        if (transport.supportsExtension(MT_PRIORITY)) {
                            smtpMessage.setMailExtension(MT_PRIORITY + "=" + attribute.getValue().value() +
                                existingMessageExtensions);
                        }
                    }
                    case REQUIRE_TLS -> {
                        if (isRequireTlsAttribute(mail)) {
                            smtpMessage.setMailExtension(REQUIRE_TLS + existingMessageExtensions);
                        }
                    }
                    default -> throw new NotImplementedException("Unknown mail attribute cannot be handled: {}", attributeName.asString());
                }
            }
        });
        return smtpMessage;
    }

    private int toJavaxRet(DsnParameters.Ret ret) {
        return switch (ret) {
            case FULL -> RETURN_FULL;
            case HDRS -> RETURN_HDRS;
            default -> throw new NotImplementedException(ret + " cannot be converted to jakarta.mail parameters");
        };
    }

    private int toJavaxNotify(EnumSet<DsnParameters.Notify> notifies) {
        return notifies.stream()
                .mapToInt(this::toJavaxNotify)
                .sum();
    }

    private int toJavaxNotify(DsnParameters.Notify notify) {
        return switch (notify) {
            case NEVER -> NOTIFY_NEVER;
            case SUCCESS -> NOTIFY_SUCCESS;
            case FAILURE -> NOTIFY_FAILURE;
            case DELAY -> NOTIFY_DELAY;
            default -> throw new NotImplementedException(notify + " cannot be converted to jakarta.mail parameters");
        };
    }

    private Properties getPropertiesForMail(Mail mail, Session session) {
        Properties props = session.getProperties();
        props.put(inContext(session, "mail.smtp.from"), mail.getMaybeSender().asString());
        return props;
    }

    /**
     * RFC 8689 section 4.2.1: such a mail only leaves over TLS (see {@link #requireTlsNotSatisfied}), with a
     * certificate that chains to a trusted root and matches the server name. The opportunistic settings of the other
     * mails (mail.smtp.ssl.trust=*, no server identity check) do not apply to it, except for the hosts that
     * mail.smtp.ssl.trust names explicitly. The pool clears these properties again when the session is passivated.
     *
     * @return whether the server has to be connected by its name for its certificate to be checked against it
     */
    private boolean requireValidatedTls(Properties props, Session session, HostAddress outgoingMailServer) {
        props.put(inContext(session, "mail.smtp.starttls.enable"), "true");
        String serverName = getHostName(outgoingMailServer);
        String trustedHosts = Optional.ofNullable(props.getProperty(inContext(session, "mail.smtp.ssl.trust")))
            .or(() -> smtpsTrustedHosts.filter(trusted -> isSmtps(session)))
            .orElse(props.getProperty("mail.smtp.ssl.trust"));
        if (isExplicitlyTrusted(trustedHosts, serverName)) {
            restoreSmtpsTrustedHosts(props, session);
            return false;
        }
        props.put(inContext(session, "mail.smtp.ssl.checkserveridentity"), "true");
        if (props.getProperty(inContext(session, "mail.smtp.ssl.socketFactory.class")) != null) {
            // The trust the operator configured
            return true;
        }
        if (isSmtps(session)) {
            // mail.smtps.ssl.trust is left unset: for TLS from the start, Angus would use it instead of this factory.
            // TLS from the start: the name is the one connected to.
            props.put(inContext(session, "mail.smtp.ssl.socketFactory"), VALIDATING_SOCKET_FACTORY);
            return true;
        }
        // Takes precedence over mail.smtp.ssl.trust. STARTTLS keeps the address our DNS resolved, but checks the name.
        props.put(inContext(session, "mail.smtp.ssl.socketFactory"), new ServerNameSSLSocketFactory(VALIDATING_SOCKET_FACTORY, serverName));
        return false;
    }

    private void restoreSmtpsTrustedHosts(Properties props, Session session) {
        if (isSmtps(session)) {
            smtpsTrustedHosts.ifPresent(trustedHosts -> props.put(SMTPS_SSL_TRUST, trustedHosts));
        }
    }

    @VisibleForTesting
    static boolean isExplicitlyTrusted(String trustedHosts, String host) {
        if (trustedHosts == null) {
            return false;
        }
        return Splitter.on(CharMatcher.whitespace()).omitEmptyStrings().splitToStream(trustedHosts)
            .anyMatch(trusted -> !trusted.equals("*") && trusted.equalsIgnoreCase(host));
    }

    private void connect(HostAddress outgoingMailServer, SMTPTransport transport, boolean connectByServerName) throws MessagingException {
        if (configuration.getAuthUser() != null) {
            transport.connect(getHostName(outgoingMailServer), configuration.getAuthUser(), configuration.getAuthPass());
        } else if (configuration.isConnectByHostname() || connectByServerName) {
            transport.connect(getHostName(outgoingMailServer), null, null);
        } else {
            transport.connect(); // connect via IP address instead of host name
        }
    }

    private String getHostName(HostAddress outgoingMailServer) {
        String host = outgoingMailServer.getHostName();
        if (!host.isEmpty() && host.charAt(host.length() - 1) == '.') {
            return host.substring(0, host.length() - 1);
        } else {
            return host;
        }
    }

    private MimeMessage adaptToTransport(MimeMessage message, SMTPTransport transport) throws MessagingException {
        if (shouldAdapt(transport)) {
            try {
                converter7Bit.convertTo7Bit(message);
            } catch (IOException e) {
                LOGGER.error("Error during the conversion to 7 bit.", e);
            }
        }
        return message;
    }

    private boolean shouldAdapt(SMTPTransport transport) {
        // If the transport is a SMTPTransport (from sun) some performance enhancement can be done.
        // If the transport is not the one developed by Sun we are not sure of how it handles the 8 bit mime stuff, so I
        // convert the message to 7bit.
        return !transport.getClass().getName().endsWith(".SMTPTransport")
                || !transport.supportsExtension(BIT_MIME_8);
        // if the message is already 8bit or binary and the server doesn't support the 8bit extension it has to be converted
        // to 7bit. Javamail api doesn't perform that conversion, but it is required to be a rfc-compliant smtp server.
    }

    private void closeTransport(Mail mail, HostAddress outgoingMailServer, SMTPTransport transport) {
        if (transport != null) {
            try {
                // James-899: transport.close() sends QUIT to the server; if that fails
                // (e.g. because the server has already closed the connection) the message
                // should be considered to be delivered because the error happened outside
                // of the mail transaction (MAIL, RCPT, DATA).
                transport.close();
            } catch (MessagingException e) {
                LOGGER.error("Warning: could not close the SMTP transport after sending mail ({}) to {} at {} for {}; " +
                                "probably the server has already closed the connection. Message is considered to be delivered. Exception: {}",
                        mail.getName(), outgoingMailServer.getHostName(), outgoingMailServer.getHost(), mail.getRecipients(), e.getMessage());
            }
            transport = null;
        }
    }


}
