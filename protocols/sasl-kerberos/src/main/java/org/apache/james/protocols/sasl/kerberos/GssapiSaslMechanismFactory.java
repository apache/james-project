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

package org.apache.james.protocols.sasl.kerberos;

import java.util.Locale;
import java.util.Optional;

import javax.security.auth.callback.UnsupportedCallbackException;
import javax.security.sasl.SaslServer;

import jakarta.inject.Inject;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.protocols.api.sasl.KerberosPrincipalLookup;
import org.apache.james.protocols.api.sasl.SaslMechanism;
import org.apache.james.protocols.api.sasl.SaslMechanismFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class GssapiSaslMechanismFactory implements SaslMechanismFactory {
    private static final Logger LOGGER = LoggerFactory.getLogger(GssapiSaslMechanismFactory.class);

    private final KeyTabPrincipalVerifier keyTabPrincipalVerifier;
    private final KerberosLoginContextFactory loginContextFactory;
    private final GssapiSaslServerFactory saslServerFactory;
    private final Optional<KerberosPrincipalLookup> principalLookup;

    /**
     * Without a {@link KerberosPrincipalLookup}: principals are resolved with the realm mapping only, and
     * {@code auth.gssapi.ldapPrincipalAttribute} and {@code auth.gssapi.ldapNormalizedPrincipalAttribute} are rejected.
     */
    public GssapiSaslMechanismFactory() {
        this(Optional.empty());
    }

    @Inject
    public GssapiSaslMechanismFactory(Optional<KerberosPrincipalLookup> principalLookup) {
        this(new KeyTabPrincipalVerifier(), new KerberosLoginContextFactory(), new JdkSaslServerFactory(), principalLookup);
    }

    GssapiSaslMechanismFactory(KeyTabPrincipalVerifier keyTabPrincipalVerifier,
                               KerberosLoginContextFactory loginContextFactory,
                               GssapiSaslServerFactory saslServerFactory) {
        this(keyTabPrincipalVerifier, loginContextFactory, saslServerFactory, Optional.empty());
    }

    GssapiSaslMechanismFactory(KeyTabPrincipalVerifier keyTabPrincipalVerifier,
                               KerberosLoginContextFactory loginContextFactory,
                               GssapiSaslServerFactory saslServerFactory,
                               Optional<KerberosPrincipalLookup> principalLookup) {
        this.keyTabPrincipalVerifier = keyTabPrincipalVerifier;
        this.loginContextFactory = loginContextFactory;
        this.saslServerFactory = saslServerFactory;
        this.principalLookup = principalLookup;
    }

    @Override
    public SaslMechanism create(HierarchicalConfiguration<ImmutableNode> serverConfiguration) throws ConfigurationException {
        GssapiSaslConfiguration configuration = GssapiSaslConfiguration.from(serverConfiguration);
        PrincipalResolver principalResolver = principalResolver(configuration);
        keyTabPrincipalVerifier.verify(configuration);
        probeAcceptorCredentials(configuration);
        return new GssapiSaslMechanism(configuration, principalResolver, loginContextFactory, saslServerFactory);
    }

    private PrincipalResolver principalResolver(GssapiSaslConfiguration configuration) throws ConfigurationException {
        if (configuration.ldapPrincipalAttribute().isPresent()) {
            String attribute = configuration.ldapPrincipalAttribute().get();
            KerberosPrincipalLookup lookup = principalLookup("ldapPrincipalAttribute");
            LOGGER.info("GSSAPI principals are resolved through the LDAP attribute {}", attribute);
            return PrincipalResolver.directory(attribute, lookup);
        }
        if (configuration.ldapNormalizedPrincipalAttribute().isPresent()) {
            String attribute = configuration.ldapNormalizedPrincipalAttribute().get();
            KerberosPrincipalLookup lookup = principalLookup("ldapNormalizedPrincipalAttribute");
            String realm = configuration.realm();
            if (!realm.equals(realm.toUpperCase(Locale.ROOT))) {
                // Client principals are canonical, their realm upper case: none could ever match
                throw new ConfigurationException("auth.gssapi.ldapNormalizedPrincipalAttribute requires the realm of auth.gssapi.principal to be upper case");
            }
            LOGGER.info("GSSAPI principals of the realm {} are resolved by their name through the LDAP attribute {}", realm, attribute);
            return PrincipalResolver.normalizedDirectory(attribute, realm, lookup);
        }
        return PrincipalResolver.realmMapping(configuration.realmMapping());
    }

    private KerberosPrincipalLookup principalLookup(String property) throws ConfigurationException {
        return principalLookup.orElseThrow(() -> new ConfigurationException(
            "auth.gssapi." + property + " requires an LDAP users repository"));
    }

    private void probeAcceptorCredentials(GssapiSaslConfiguration configuration) throws ConfigurationException {
        try (KerberosLoginContext loginContext = loginContextFactory.login(configuration)) {
            SaslServer saslServer = SubjectSaslServer.create(loginContext.subject(), saslServerFactory, configuration, callbacks -> {
                if (callbacks.length > 0) {
                    throw new UnsupportedCallbackException(callbacks[0]);
                }
            });
            SubjectSaslServer.dispose(loginContext.subject(), saslServer);
        } catch (Exception e) {
            throw new ConfigurationException("Unable to acquire configured GSSAPI acceptor credentials", e);
        }
    }
}
