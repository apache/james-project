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

package org.apache.james.protocols.smtp.core.esmtp;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import jakarta.inject.Inject;

import org.apache.commons.lang3.StringUtils;
import org.apache.james.metrics.api.MetricFactory;
import org.apache.james.protocols.api.ProtocolSession.AttachmentKey;
import org.apache.james.protocols.api.ProtocolSession.State;
import org.apache.james.protocols.api.Request;
import org.apache.james.protocols.api.Response;
import org.apache.james.protocols.smtp.SMTPResponse;
import org.apache.james.protocols.smtp.SMTPRetCode;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.core.AbstractHookableCmdHandler;
import org.apache.james.protocols.smtp.dsn.DSNStatus;
import org.apache.james.protocols.smtp.hook.HeloHook;
import org.apache.james.protocols.smtp.hook.HookResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.google.common.net.InetAddresses;
import com.google.common.net.InternetDomainName;

/**
 * Handles EHLO command
 */
public class EhloCmdHandler extends AbstractHookableCmdHandler<HeloHook> implements EhloExtension {

    /**
     * The name of the command handled by the command handler
     */
    private static final String COMMAND_NAME = "EHLO";
    private static final Collection<String> COMMANDS = ImmutableSet.of(COMMAND_NAME);
    // see http://issues.apache.org/jira/browse/JAMES-419
    private static final List<String> ESMTP_FEATURES = ImmutableList.of("PIPELINING", "ENHANCEDSTATUSCODES", "8BITMIME");
    private static final Response DOMAIN_ADDRESS_REQUIRED = new SMTPResponse(SMTPRetCode.SYNTAX_ERROR_ARGUMENTS, DSNStatus.getStatus(DSNStatus.PERMANENT, DSNStatus.DELIVERY_INVALID_ARG) + " Domain address required: " + COMMAND_NAME).immutable();
    private static final Logger LOGGER = LoggerFactory.getLogger(EhloCmdHandler.class);
    private static final CharMatcher ALPHANUMERIC_MATCHER = CharMatcher.inRange('a', 'z')
        .or(CharMatcher.inRange('A', 'Z'))
        .or(CharMatcher.inRange('0', '9'));
    private static final CharMatcher LABEL_CHAR_MATCHER = ALPHANUMERIC_MATCHER.or(CharMatcher.is('-'));
    private static final CharMatcher OPAQUE_IDENTIFIER_MATCHER = ALPHANUMERIC_MATCHER.or(CharMatcher.is(':'));
    // RFC 6874 unreserved characters
    private static final CharMatcher IPV6_ZONE_MATCHER = ALPHANUMERIC_MATCHER.or(CharMatcher.anyOf("._~-"));
    private static final Splitter LABEL_SPLITTER = Splitter.on('.');
    private static final int MAX_HOSTNAME_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;

    private List<EhloExtension> ehloExtensions;

    @Inject
    public EhloCmdHandler(MetricFactory metricFactory) {
        super(metricFactory);
    }

    @Override
    public Response onCommand(SMTPSession session, Request request) {
        return restoringStateWhenRefused(session, () -> super.onCommand(session, request));
    }

    /**
     * Handler method called upon receipt of a EHLO command. Responds with a
     * greeting and informs the client whether client authentication is
     * required.
     * 
     * @param session
     *            SMTP session object
     * @param argument
     *            the argument passed in with the command by the SMTP client
     */
    private Response doEHLO(SMTPSession session, String argument) {
        SMTPResponse resp = new SMTPResponse(SMTPRetCode.MAIL_OK, new StringBuilder(session.getConfiguration().getHelloName()).append(" Hello ").append(argument)
                .append(" [")
                .append(session.getRemoteAddress().getAddress().getHostAddress()).append("]"));
        
        session.setAttachment(SMTPSession.CURRENT_HELO_MODE,
                COMMAND_NAME, State.Connection);

        processExtensions(session, resp);

        LOGGER.debug("EHLO {}", StringUtils.abbreviate(argument, 80));
 
        return resp;
    }

    /**
     * Runs a HELO/EHLO command. RFC 5321 section 4.1.4: the server must stay, after refusing it, in the state it was in
     * before receiving it. The open transaction and the name of the last accepted command are thus set back.
     */
    public static Response restoringStateWhenRefused(SMTPSession session, Supplier<Response> command) {
        Map<AttachmentKey<?>, Object> previousState = ImmutableMap.copyOf(session.getState());
        Optional<String> previousName = session.getAttachment(SMTPSession.CURRENT_HELO_NAME, State.Connection);
        boolean accepted = false;
        try {
            Response response = command.get();
            accepted = response.getRetCode().equals(SMTPRetCode.MAIL_OK);
            return response;
        } finally {
            if (!accepted) {
                session.getState().clear();
                session.getState().putAll(previousState);
                previousName.ifPresentOrElse(
                    name -> session.setAttachment(SMTPSession.CURRENT_HELO_NAME, name, State.Connection),
                    () -> session.removeAttachment(SMTPSession.CURRENT_HELO_NAME, State.Connection));
            }
        }
    }

    public static boolean isValid(String argument) {
        String hostname = unquote(argument);

        // Guava accepts anything after the % of an IPv6 address
        return hasValidIpv6Zone(hostname) && isValidHostname(hostname);
    }

    private static boolean hasValidIpv6Zone(String hostname) {
        int zone = hostname.indexOf('%');
        return zone == -1 || IPV6_ZONE_MATCHER.matchesAllOf(hostname.substring(zone + 1));
    }

    private static boolean isValidHostname(String hostname) {
        // Without [] Guava attempt to parse IPV4
        return InetAddresses.isUriInetAddress(hostname)
            // Guava tries parsing IPv6 if and only if wrapped by []
            || InetAddresses.isUriInetAddress("[" + removeEmIPV6Prefix(hostname) + "]")
            // Guava's InternetDomainName requires labels to start with a letter (RFC 1034),
            // but RFC 1123 / RFC 5321 allow labels to start with a digit (e.g. "2s1n").
            // We keep Guava as a fast path and fall back to our own RFC 5321 validator.
            || InternetDomainName.isValid(hostname)
            || emClientCompatibility(hostname)
            || isOpaqueIdentifier(hostname)
            || isRfc5321Hostname(hostname);
    }

    // RFC 5321 §4.1.2 / RFC 1123 §2.1: labels may start with a letter or digit,
    // contain letters/digits/hyphens, and must not start or end with a hyphen.
    // Validated character-by-character to avoid any regex backtracking (ReDoS).
    private static boolean isRfc5321Hostname(String hostname) {
        if (hostname.isEmpty() || hostname.length() > MAX_HOSTNAME_LENGTH) {
            return false;
        }
        return LABEL_SPLITTER.splitToStream(hostname)
            .allMatch(EhloCmdHandler::isValidRfc1123Label);
    }

    private static boolean isValidRfc1123Label(String label) {
        if (label.isEmpty() || label.length() > MAX_LABEL_LENGTH) {
            return false;
        }
        if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
            return false;
        }
        return LABEL_CHAR_MATCHER.matchesAllOf(label);
    }

    // Some clients uses hostname (CF JAMES-4066) or MAC address, neither of which is a domain nor an
    // address-literal.
    private static boolean isOpaqueIdentifier(String hostname) {
        return ALPHANUMERIC_MATCHER.matchesAnyOf(hostname)
            && OPAQUE_IDENTIFIER_MATCHER.matchesAllOf(hostname);
    }

    // CF JAMES-4040 IPv6v4-full https://datatracker.ietf.org/doc/html/rfc5321
    private static boolean emClientCompatibility(String hostname) {
        int separator = hostname.lastIndexOf(':');
        if (separator == -1 || separator == hostname.length() - 1) {
            return false;
        }
        String ipv4 = hostname.substring(separator + 1);
        String ipv6 = removeEmIPV6Prefix(hostname.substring(0, separator));

        boolean isIPv6 = InetAddresses.isInetAddress(ipv6)
            || InetAddresses.isUriInetAddress(ipv6)
            || InetAddresses.isUriInetAddress("[" + ipv6 + "]");
        return InetAddresses.isInetAddress(ipv4)
            && isIPv6;
    }

    private static String removeEmIPV6Prefix(String ipv6) {
        if (ipv6.toLowerCase(Locale.US).startsWith("ipv6:")) {
            ipv6 = ipv6.substring(5);
        }
        return ipv6;
    }

    private static String unquote(String argument) {
        if (argument.startsWith("[") && argument.endsWith("]")) {
            return argument.substring(1, argument.length() - 1);
        }
        return argument;
    }

    @Override
    public Collection<String> getImplCommands() {
        return COMMANDS;
    }

    @Override
    public List<Class<?>> getMarkerInterfaces() {
        List<Class<?>> classes = super.getMarkerInterfaces();
        classes.add(EhloExtension.class);
        return classes;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void wireExtensions(Class<?> interfaceName, List<?> extension) {
        super.wireExtensions(interfaceName, extension);
        if (EhloExtension.class.equals(interfaceName)) {
            this.ehloExtensions = (List<EhloExtension>) extension;
        }
    }

    /**
     * Process the ehloExtensions
     * 
     * @param session SMTPSession 
     * @param resp SMTPResponse
     */
    private void processExtensions(SMTPSession session, SMTPResponse resp) {
        if (ehloExtensions != null) {
            for (EhloExtension ehloExtension : ehloExtensions) {
                List<String> lines = ehloExtension.getImplementedEsmtpFeatures(session);
                if (lines != null) {
                    for (String line : lines) {
                        resp.appendLine(line);
                    }
                }
            }
        }
    }

    @Override
    protected Response doCoreCmd(SMTPSession session, String command,
                                 String parameters) {
        return doEHLO(session, parameters);
    }

    @Override
    protected Response doFilterChecks(SMTPSession session, String command,
                                      String parameters) {
        session.resetState();

        if (parameters == null) {
            return DOMAIN_ADDRESS_REQUIRED;
        } else if (!isValid(parameters)) {
            // Validate before storing: a rejected argument must not become the HELO name of the session
            LOGGER.error("Invalid EHLO argument received: {} which must be a domain name or an IP address.", parameters);
            return new SMTPResponse(SMTPRetCode.SYNTAX_ERROR_ARGUMENTS,
                DSNStatus.getStatus(DSNStatus.PERMANENT, DSNStatus.DELIVERY_SYNTAX) + " Invalid domain name or ip supplied as HELO argument");
        } else {
            // store provided name
            session.setAttachment(SMTPSession.CURRENT_HELO_NAME, parameters, State.Connection);
            return null;
        }
    }

    @Override
    protected Class<HeloHook> getHookInterface() {
        return HeloHook.class;
    }

    @Override
    protected HookResult callHook(HeloHook rawHook, SMTPSession session, String parameters) {
        return rawHook.doHelo(session, parameters);
    }



    @Override
    public List<String> getImplementedEsmtpFeatures(SMTPSession session) {
        ImmutableSet<String> esmtpFeatures = ImmutableSet.<String>builder()
            .addAll(ESMTP_FEATURES)
            .addAll(getHooks().stream()
                .flatMap(heloHook -> heloHook.implementedEsmtpFeatures(session).stream())
                .collect(ImmutableList.toImmutableList()))
            .build();

        return ImmutableList.copyOf(
            Sets.difference(esmtpFeatures,
                session.disabledFeatures()));
    }

}
