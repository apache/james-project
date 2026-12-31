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
package org.apache.james.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Date;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMultipart;

import org.apache.james.core.builder.MimeMessageBuilder;
import org.apache.james.transport.mailets.SMIMESign;
import org.apache.mailet.base.test.FakeMailetConfig;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.cms.SignerInformation;
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder;
import org.bouncycastle.mail.smime.SMIMESigned;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SMIMEKeyHolderTest {
    private static final String PASSWORD = "secret";

    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"RSA,2048,SHA256withRSA", "RSASSA-PSS,2048,SHA256withRSAandMGF1", "EC,256,SHA256withECDSA", "DSA,2048,SHA256withDSA"})
    void generateShouldSignWithSha256(String keyAlgorithm, int keySize, String certificateSignature) throws Exception {
        KeyPair keyPair = keyPair(keyAlgorithm, keySize);
        X509Certificate certificate = selfSigned(keyPair, certificateSignature);
        SMIMEKeyHolder testee = new SMIMEKeyHolder(keyStore(keyPair, certificate).toString(), PASSWORD, "key", PASSWORD, "PKCS12");

        MimeMultipart signed = testee.generate(MimeMessageBuilder.mimeMessageBuilder()
            .setSubject("subject")
            .setText("Hello")
            .build());

        SignerInformation signer = new SMIMESigned(signed).getSignerInfos().getSigners().iterator().next();
        assertThat(signer.getDigestAlgOID()).isEqualTo(NISTObjectIdentifiers.id_sha256.getId());
        assertThat(signer.verify(new JcaSimpleSignerInfoVerifierBuilder().setProvider("BC").build(certificate))).isTrue();
    }

    @Test
    void theSigningMailetShouldRefuseAtStartupAKeyItCanNotSignWith() throws Exception {
        KeyPair keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path keyStore = keyStore(keyPair, selfSigned(keyPair, "Ed25519"));

        assertThatThrownBy(() -> new SMIMESign().init(FakeMailetConfig.builder()
                .mailetName("SMIMESign")
                .setProperty("keyStoreFileName", keyStore.toString())
                .setProperty("keyStorePassword", PASSWORD)
                .setProperty("keyStoreType", "PKCS12")
                .build()))
            .isInstanceOf(MessagingException.class)
            .hasRootCauseInstanceOf(OperatorCreationException.class)
            .rootCause()
            .hasMessageContaining(keyPair.getPrivate().getAlgorithm());
    }

    private KeyPair keyPair(String algorithm, int size) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
        generator.initialize(size);
        return generator.generateKeyPair();
    }

    private X509Certificate selfSigned(KeyPair keyPair, String signatureAlgorithm) throws Exception {
        X500Name name = new X500Name("CN=signer");
        return new JcaX509CertificateConverter().getCertificate(
            new JcaX509v3CertificateBuilder(name, BigInteger.ONE, new Date(System.currentTimeMillis() - 3_600_000),
                new Date(System.currentTimeMillis() + 3_600_000), name, keyPair.getPublic())
                .build(new JcaContentSignerBuilder(signatureAlgorithm).build(keyPair.getPrivate())));
    }

    private Path keyStore(KeyPair keyPair, X509Certificate certificate) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("key", keyPair.getPrivate(), PASSWORD.toCharArray(), new Certificate[] {certificate});
        Path file = directory.resolve("keystore.p12");
        try (OutputStream output = Files.newOutputStream(file)) {
            keyStore.store(output, PASSWORD.toCharArray());
        }
        return file;
    }
}
