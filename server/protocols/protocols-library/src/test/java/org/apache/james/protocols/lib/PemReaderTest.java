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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PemReaderTest {
    private static final Optional<char[]> PASSWORD = Optional.of("james".toCharArray());

    private static InputStream resource(String name) {
        return ClassLoader.getSystemResourceAsStream("pem/" + name);
    }

    @ParameterizedTest
    @CsvSource({
        "rsa-pkcs1.pem, RSA",
        "rsa-pkcs8.pem, RSA",
        "ec-sec1.pem, EC",
        "ec-pkcs8.pem, EC",
        "ed25519-pkcs8.pem, EdDSA"
    })
    void readPrivateKeyShouldSupportUnencryptedKeys(String file, String algorithm) throws Exception {
        PrivateKey privateKey = PemReader.readPrivateKey(resource(file), Optional.empty());

        assertThat(privateKey.getAlgorithm()).isEqualTo(algorithm);
    }

    @ParameterizedTest
    @CsvSource({
        "rsa-pkcs1-aes256.pem, RSA",
        "rsa-pkcs1-des3.pem, RSA",
        "rsa-pkcs8-encrypted.pem, RSA",
        "ec-sec1-aes256.pem, EC",
        "ec-pkcs8-encrypted.pem, EC"
    })
    void readPrivateKeyShouldSupportEncryptedKeys(String file, String algorithm) throws Exception {
        PrivateKey privateKey = PemReader.readPrivateKey(resource(file), PASSWORD);

        assertThat(privateKey.getAlgorithm()).isEqualTo(algorithm);
    }

    @ParameterizedTest
    @CsvSource({"rsa-pkcs1-aes256.pem", "rsa-pkcs1-des3.pem", "rsa-pkcs8-encrypted.pem", "ec-sec1-aes256.pem", "ec-pkcs8-encrypted.pem"})
    void readPrivateKeyShouldDecryptToTheSameKeyAsTheUnencryptedOne(String file) throws Exception {
        String unencrypted = file.startsWith("rsa") ? "rsa-pkcs8.pem" : "ec-pkcs8.pem";

        assertThat(secret(PemReader.readPrivateKey(resource(file), PASSWORD)))
            .isEqualTo(secret(PemReader.readPrivateKey(resource(unencrypted), Optional.empty())));
    }

    // Compares key material rather than encodings: SEC1 keys may carry optional curve parameters
    private static BigInteger secret(PrivateKey privateKey) {
        if (privateKey instanceof RSAPrivateKey rsaPrivateKey) {
            return rsaPrivateKey.getPrivateExponent();
        }
        return ((ECPrivateKey) privateKey).getS();
    }

    @ParameterizedTest
    @CsvSource({"rsa-pkcs1-aes256.pem", "rsa-pkcs1-des3.pem", "rsa-pkcs8-encrypted.pem", "ec-sec1-aes256.pem", "ec-pkcs8-encrypted.pem"})
    void readPrivateKeyShouldThrowWhenEncryptedKeyWithoutPassword(String file) {
        assertThatThrownBy(() -> PemReader.readPrivateKey(resource(file), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("A password is mandatory with an encrypted key");
    }

    @ParameterizedTest
    @CsvSource({"rsa-pkcs1-aes256.pem", "rsa-pkcs1-des3.pem", "rsa-pkcs8-encrypted.pem", "ec-sec1-aes256.pem", "ec-pkcs8-encrypted.pem"})
    void readPrivateKeyShouldThrowWhenEncryptedKeyWithWrongPassword(String file) {
        assertThatThrownBy(() -> PemReader.readPrivateKey(resource(file), Optional.of("wrong".toCharArray())))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Unable to decrypt the private key: is the secret correct?");
    }

    @Test
    void readPrivateKeyShouldIgnorePasswordWhenKeyIsNotEncrypted() throws Exception {
        assertThat(PemReader.readPrivateKey(resource("ec-sec1.pem"), PASSWORD).getAlgorithm())
            .isEqualTo("EC");
    }

    @Test
    void readPrivateKeyShouldThrowWhenNoKey() {
        assertThatThrownBy(() -> PemReader.readPrivateKey(resource("rsa-certificate.pem"), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("No PEM encoded private key found");
    }

    @Test
    void readCertificatesShouldSkipTextOutsideOfPemBlocks() throws Exception {
        assertThat(PemReader.readCertificates(resource("ec-certificate-with-text.pem")))
            .extracting(certificate -> certificate.getSubjectX500Principal().getName())
            .containsExactly("CN=james.local");
    }

    @Test
    void readCertificatesShouldReadTheWholeChain() throws Exception {
        byte[] chain = (read("ec-certificate-with-text.pem") + read("rsa-certificate.pem")).getBytes(StandardCharsets.US_ASCII);

        assertThat(PemReader.readCertificates(new ByteArrayInputStream(chain)))
            .extracting(X509Certificate::getSigAlgName)
            .containsExactly("SHA256withECDSA", "SHA256withRSA");
    }

    @Test
    void readCertificatesShouldIgnoreUnknownPemBlocks() throws Exception {
        String dhParameters = """
            -----BEGIN DH PARAMETERS-----
            MAgCAQsCAQI=
            -----END DH PARAMETERS-----
            """;
        byte[] chain = (dhParameters + read("rsa-certificate.pem") + dhParameters).getBytes(StandardCharsets.US_ASCII);

        assertThat(PemReader.readCertificates(new ByteArrayInputStream(chain)))
            .extracting(X509Certificate::getSigAlgName)
            .containsExactly("SHA256withRSA");
    }

    @Test
    void readPrivateKeyShouldIgnoreUnknownPemBlocks() throws Exception {
        byte[] key = ("""
            -----BEGIN DH PARAMETERS-----
            MAgCAQsCAQI=
            -----END DH PARAMETERS-----
            """ + read("ec-sec1.pem")).getBytes(StandardCharsets.US_ASCII);

        assertThat(PemReader.readPrivateKey(new ByteArrayInputStream(key), Optional.empty()).getAlgorithm())
            .isEqualTo("EC");
    }

    @Test
    void readCertificatesShouldIgnoreLeadingByteOrderMark() throws Exception {
        byte[] chain = ("\uFEFF" + read("rsa-certificate.pem") + read("ec-certificate-with-text.pem")).getBytes(StandardCharsets.UTF_8);

        assertThat(PemReader.readCertificates(new ByteArrayInputStream(chain)))
            .extracting(X509Certificate::getSigAlgName)
            .containsExactly("SHA256withRSA", "SHA256withECDSA");
    }

    @Test
    void readPrivateKeyShouldIgnoreLeadingByteOrderMark() throws Exception {
        byte[] key = ("\uFEFF" + read("rsa-pkcs1-aes256.pem")).getBytes(StandardCharsets.UTF_8);

        assertThat(PemReader.readPrivateKey(new ByteArrayInputStream(key), PASSWORD).getAlgorithm())
            .isEqualTo("RSA");
    }

    @Test
    void readCertificatesShouldSupportOpenSslTrustedCertificates() throws Exception {
        byte[] chain = (read("ec-certificate-with-text.pem") + read("rsa-trusted-certificate.pem")).getBytes(StandardCharsets.US_ASCII);

        assertThat(PemReader.readCertificates(new ByteArrayInputStream(chain)))
            .extracting(X509Certificate::getSigAlgName)
            .containsExactly("SHA256withECDSA", "SHA256withRSA");
    }

    @Test
    void readCertificatesShouldSupportBlocksOnOneLine() throws Exception {
        // As written by echo $CERT: newlines become spaces
        byte[] chain = oneLine(read("rsa-certificate.pem") + read("ec-certificate-with-text.pem")).getBytes(StandardCharsets.US_ASCII);

        assertThat(PemReader.readCertificates(new ByteArrayInputStream(chain)))
            .extracting(X509Certificate::getSigAlgName)
            .containsExactly("SHA256withRSA", "SHA256withECDSA");
    }

    @ParameterizedTest
    @CsvSource({
        "rsa-pkcs1.pem, RSA",
        "rsa-pkcs8.pem, RSA",
        "ec-sec1.pem, EC",
        "ec-pkcs8.pem, EC"
    })
    void readPrivateKeyShouldSupportBlocksOnOneLine(String file, String algorithm) throws Exception {
        byte[] key = oneLine(read(file)).getBytes(StandardCharsets.US_ASCII);

        assertThat(PemReader.readPrivateKey(new ByteArrayInputStream(key), Optional.empty()).getAlgorithm())
            .isEqualTo(algorithm);
    }

    @Test
    void readPrivateKeyShouldSupportEncryptedPkcs8BlocksOnOneLine() throws Exception {
        byte[] key = oneLine(read("rsa-pkcs8-encrypted.pem")).getBytes(StandardCharsets.US_ASCII);

        assertThat(PemReader.readPrivateKey(new ByteArrayInputStream(key), PASSWORD).getAlgorithm())
            .isEqualTo("RSA");
    }

    private static String oneLine(String pem) {
        return pem.replaceAll("\\s+", " ");
    }

    @Test
    void readCertificatesShouldThrowWhenNoCertificate() {
        assertThatThrownBy(() -> PemReader.readCertificates(resource("rsa-pkcs8.pem")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("No PEM encoded certificate found");
    }

    private static String read(String file) throws IOException {
        try (InputStream inputStream = resource(file)) {
            return new String(inputStream.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }
}
