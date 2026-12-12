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

package org.apache.james.protocols.lib;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertPathBuilder;
import java.security.cert.Certificate;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXRevocationChecker;
import java.security.cert.X509CertSelector;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import javax.net.ssl.CertPathTrustManagerParameters;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

import jakarta.inject.Inject;

import org.apache.james.filesystem.api.FileSystem;
import org.apache.james.protocols.netty.Encryption;
import org.apache.james.protocols.netty.SslConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class LegacyJavaEncryptionFactory implements Encryption.Factory {
    private static final Logger LOGGER = LoggerFactory.getLogger(LegacyJavaEncryptionFactory.class);
    private static final String PEM_KEY_ALIAS = "james";
    private static final int IN_MEMORY_KEYSTORE_PASSWORD_LENGTH = 32;

    private final FileSystem fileSystem;

    @Inject
    public LegacyJavaEncryptionFactory(FileSystem fileSystem) {
        this.fileSystem = fileSystem;
    }

    @Override
    public Encryption create(SslConfig sslConfig) throws Exception {
        KeyManager[] keyManagers = keyManagers(sslConfig);
        TrustManager[] trustManagers = trustManagers(sslConfig).orElse(null);

        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers, trustManagers, null);

        sslConfig.getSessionCacheSize().ifPresent(size -> context.getServerSessionContext().setSessionCacheSize(size));
        sslConfig.getSessionCacheTimeout().map(Duration::toSeconds).map(Math::toIntExact).ifPresent(timeout -> context.getServerSessionContext().setSessionTimeout(timeout));

        if (sslConfig.useStartTLS()) {
            return Encryption.createStartTls(context, sslConfig.getEnabledCipherSuites(), sslConfig.getEnabledProtocols(), sslConfig.getClientAuth());
        } else {
           return Encryption.createTls(context, sslConfig.getEnabledCipherSuites(), sslConfig.getEnabledProtocols(), sslConfig.getClientAuth());
        }
    }

    private KeyManager[] keyManagers(SslConfig sslConfig) throws Exception {
        if (sslConfig.getKeystore() != null) {
            return keystoreKeyManagers(sslConfig);
        }
        return pemKeyManagers(sslConfig);
    }

    private KeyManager[] keystoreKeyManagers(SslConfig sslConfig) throws Exception {
        char[] password = Optional.ofNullable(sslConfig.getSecret())
                .orElse("")
                .toCharArray();
        File keystoreFile = fileSystem.getFile(sslConfig.getKeystore());
        if (!keystoreFile.exists()) {
            throw new FileNotFoundException("Keystore " + sslConfig.getKeystore() + " not found: provide a keystore at this location, "
                + "or point the keystore setting to an existing one (Guice applications can also generate one "
                + "with the --generate-keystore option)");
        }
        LOGGER.debug("Building SSL config for keystore({}) at {}", sslConfig.getKeystoreType(), keystoreFile.toPath().toAbsolutePath());
        KeyStore keyStore = loadKeyStore(keystoreFile, sslConfig.getKeystoreType(), password);
        return keyManagers(keyStore, password);
    }

    private KeyManager[] pemKeyManagers(SslConfig sslConfig) throws Exception {
        List<X509Certificate> certificates;
        try (InputStream certificatesStream = fileSystem.getResource(sslConfig.getCertificates())) {
            certificates = PemReader.readCertificates(certificatesStream);
        }
        PrivateKey privateKey;
        try (InputStream privateKeyStream = fileSystem.getResource(sslConfig.getPrivateKey())) {
            privateKey = PemReader.readPrivateKey(privateKeyStream, Optional.ofNullable(sslConfig.getSecret()).map(String::toCharArray));
        }

        char[] inMemoryPassword = randomPassword();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry(PEM_KEY_ALIAS, privateKey, inMemoryPassword, certificates.toArray(Certificate[]::new));
        return keyManagers(keyStore, inMemoryPassword);
    }

    private static char[] randomPassword() {
        SecureRandom random = new SecureRandom();
        char[] password = new char[IN_MEMORY_KEYSTORE_PASSWORD_LENGTH];
        for (int i = 0; i < password.length; i++) {
            password[i] = (char) ('!' + random.nextInt('~' - '!' + 1));
        }
        return password;
    }

    private static KeyManager[] keyManagers(KeyStore keyStore, char[] password) throws Exception {
        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, password);
        return keyManagerFactory.getKeyManagers();
    }

    private Optional<TrustManager[]> trustManagers(SslConfig sslConfig) throws Exception {
        if (sslConfig.getClientAuth() == null || sslConfig.getTruststore() == null) {
            return Optional.empty();
        }
        KeyStore trustStore = loadKeyStore(fileSystem.getFile(sslConfig.getTruststore()), sslConfig.getTruststoreType(), sslConfig.getTruststoreSecret());
        TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        if (sslConfig.ocspCRLChecksEnabled()) {
            trustManagerFactory.init(revocationCheckingParameters(trustStore));
        } else {
            trustManagerFactory.init(trustStore);
        }
        return Optional.of(trustManagerFactory.getTrustManagers());
    }

    private static KeyStore loadKeyStore(File file, String type, char[] password) throws Exception {
        KeyStore keyStore = KeyStore.getInstance(type);
        try (InputStream inputStream = Files.newInputStream(file.toPath())) {
            keyStore.load(inputStream, password);
        }
        return keyStore;
    }

    private static CertPathTrustManagerParameters revocationCheckingParameters(KeyStore trustStore) throws Exception {
        PKIXBuilderParameters pkixBuilderParameters = new PKIXBuilderParameters(trustStore, new X509CertSelector());
        pkixBuilderParameters.addCertPathChecker(revocationChecker());
        return new CertPathTrustManagerParameters(pkixBuilderParameters);
    }

    private static PKIXRevocationChecker revocationChecker() throws NoSuchAlgorithmException {
        CertPathBuilder certPathBuilder = CertPathBuilder.getInstance("PKIX");
        PKIXRevocationChecker revocationChecker = (PKIXRevocationChecker) certPathBuilder.getRevocationChecker();
        revocationChecker.setOptions(EnumSet.of(PKIXRevocationChecker.Option.NO_FALLBACK));
        return revocationChecker;
    }
}
