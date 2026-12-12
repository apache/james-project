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

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMEncryptedKeyPair;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.X509TrustedCertificateBlock;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8DecryptorProviderBuilder;
import org.bouncycastle.openssl.jcajce.JcePEMDecryptorProviderBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo;
import org.bouncycastle.pkcs.PKCSException;
import org.bouncycastle.util.io.pem.PemObject;
import org.bouncycastle.util.io.pem.PemWriter;

/**
 * Reads PEM encoded certificate chains and private keys.
 *
 * Supported private key formats:
 * <ul>
 *     <li>PKCS#8 ({@code BEGIN PRIVATE KEY}), any algorithm known by the JVM (RSA, EC, EdDSA...)</li>
 *     <li>Encrypted PKCS#8 ({@code BEGIN ENCRYPTED PRIVATE KEY})</li>
 *     <li>PKCS#1 RSA keys ({@code BEGIN RSA PRIVATE KEY})</li>
 *     <li>SEC1 EC keys ({@code BEGIN EC PRIVATE KEY}), optionally preceded by an {@code EC PARAMETERS} block</li>
 *     <li>Legacy OpenSSL encryption of PKCS#1 and SEC1 keys ({@code Proc-Type: 4,ENCRYPTED} headers)</li>
 * </ul>
 *
 * Text outside of PEM blocks, a leading UTF-8 byte order mark and PEM blocks of unknown types
 * (eg {@code DH PARAMETERS}) are ignored.
 *
 * The Bouncy Castle provider is only used for decrypting keys and is not registered globally.
 */
class PemReader {
    private static final Provider BOUNCY_CASTLE = new BouncyCastleProvider();
    private static final char BYTE_ORDER_MARK = '\uFEFF';
    private static final Pattern PEM_BLOCK = Pattern.compile("-----BEGIN ([^-]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);
    private static final Pattern WHITESPACES = Pattern.compile("\\s+");

    static List<X509Certificate> readCertificates(InputStream inputStream) throws IOException, CertificateException {
        JcaX509CertificateConverter converter = new JcaX509CertificateConverter();
        List<X509Certificate> certificates = new ArrayList<>();
        try (PEMParser parser = parser(inputStream)) {
            Object pemObject;
            while ((pemObject = parser.readObject()) != null) {
                if (pemObject instanceof X509CertificateHolder certificateHolder) {
                    certificates.add(converter.getCertificate(certificateHolder));
                }
                if (pemObject instanceof X509TrustedCertificateBlock trustedCertificateBlock) {
                    // OpenSSL TRUSTED CERTIFICATE: the trust settings are dropped, the certificate is kept
                    certificates.add(converter.getCertificate(trustedCertificateBlock.getCertificateHolder()));
                }
            }
        }
        if (certificates.isEmpty()) {
            throw new IllegalArgumentException("No PEM encoded certificate found");
        }
        return certificates;
    }

    static PrivateKey readPrivateKey(InputStream inputStream, Optional<char[]> password) throws IOException {
        try (PEMParser parser = parser(inputStream)) {
            Object pemObject;
            while ((pemObject = parser.readObject()) != null) {
                Optional<PrivateKeyInfo> privateKeyInfo = asPrivateKeyInfo(pemObject, password);
                if (privateKeyInfo.isPresent()) {
                    return new JcaPEMKeyConverter().getPrivateKey(privateKeyInfo.get());
                }
            }
        }
        throw new IllegalArgumentException("No PEM encoded private key found");
    }

    /**
     * {@link PEMParser} fails on PEM block types it does not know, misses a first block preceded by a byte order mark,
     * and blocks whose base64 body is not on its own lines (eg written on one line by {@code echo $CERT}):
     * reflow the blocks and keep only the ones it supports.
     */
    private static PEMParser parser(InputStream inputStream) throws IOException {
        String content = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        if (!content.isEmpty() && content.charAt(0) == BYTE_ORDER_MARK) {
            content = content.substring(1);
        }
        Set<String> supportedTypes = new PEMParser(new StringReader("")).getSupportedTypes();

        StringWriter supportedBlocks = new StringWriter();
        try (org.bouncycastle.util.io.pem.PemReader pemReader = new org.bouncycastle.util.io.pem.PemReader(new StringReader(reflow(content)));
             PemWriter pemWriter = new PemWriter(supportedBlocks)) {
            PemObject pemObject;
            while ((pemObject = pemReader.readPemObject()) != null) {
                if (supportedTypes.contains(pemObject.getType())) {
                    pemWriter.writeObject(pemObject);
                }
            }
        }
        return new PEMParser(new StringReader(supportedBlocks.toString()));
    }

    /**
     * Puts the markers of each PEM block on their own lines, and its base64 body without whitespaces in between.
     *
     * Blocks carrying headers (legacy OpenSSL encryption) are left untouched: once on one line, headers can not
     * be told apart from the body.
     */
    private static String reflow(String content) {
        Matcher matcher = PEM_BLOCK.matcher(content);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String type = matcher.group(1);
            String body = matcher.group(2);
            if (body.indexOf(':') >= 0) {
                matcher.appendReplacement(result, Matcher.quoteReplacement(matcher.group()));
            } else {
                matcher.appendReplacement(result, Matcher.quoteReplacement("\n-----BEGIN " + type + "-----\n"
                    + WHITESPACES.matcher(body).replaceAll("")
                    + "\n-----END " + type + "-----\n"));
            }
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static Optional<PrivateKeyInfo> asPrivateKeyInfo(Object pemObject, Optional<char[]> password) throws IOException {
        if (pemObject instanceof PrivateKeyInfo privateKeyInfo) {
            return Optional.of(privateKeyInfo);
        }
        if (pemObject instanceof PEMKeyPair keyPair) {
            return Optional.of(keyPair.getPrivateKeyInfo());
        }
        if (pemObject instanceof PEMEncryptedKeyPair encryptedKeyPair) {
            return Optional.of(decrypt(encryptedKeyPair, requirePassword(password)));
        }
        if (pemObject instanceof PKCS8EncryptedPrivateKeyInfo encryptedPrivateKeyInfo) {
            return Optional.of(decrypt(encryptedPrivateKeyInfo, requirePassword(password)));
        }
        // Other PEM blocks (EC PARAMETERS, certificates...) are skipped
        return Optional.empty();
    }

    private static PrivateKeyInfo decrypt(PEMEncryptedKeyPair encryptedKeyPair, char[] password) {
        try {
            return encryptedKeyPair.decryptKeyPair(new JcePEMDecryptorProviderBuilder()
                    .setProvider(BOUNCY_CASTLE)
                    .build(password))
                .getPrivateKeyInfo();
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("Unable to decrypt the private key: is the secret correct?", e);
        }
    }

    private static PrivateKeyInfo decrypt(PKCS8EncryptedPrivateKeyInfo encryptedPrivateKeyInfo, char[] password) {
        try {
            return encryptedPrivateKeyInfo.decryptPrivateKeyInfo(new JceOpenSSLPKCS8DecryptorProviderBuilder()
                .setProvider(BOUNCY_CASTLE)
                .build(password));
        } catch (OperatorCreationException | PKCSException | RuntimeException e) {
            throw new IllegalArgumentException("Unable to decrypt the private key: is the secret correct?", e);
        }
    }

    private static char[] requirePassword(Optional<char[]> password) {
        return password.orElseThrow(() -> new IllegalArgumentException("A password is mandatory with an encrypted key"));
    }
}
