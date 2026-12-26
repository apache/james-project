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

package org.apache.james.utils;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Set;

import jakarta.inject.Inject;

import org.apache.james.filesystem.api.FileSystem;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class KeystoreCreator {
    private static final Logger LOGGER = LoggerFactory.getLogger(KeystoreCreator.class);
    private static final Set<PosixFilePermission> OWNER_ONLY = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    private final FileSystem fileSystem;

    @Inject
    public KeystoreCreator(FileSystem fileSystem) {
        this.fileSystem = fileSystem;
    }

    public void generateKeystore(String location, String passwordString, String keystoreType) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(4096);
        KeyPair keyPair = kpg.generateKeyPair();

        X500Name subjName = new X500Name("CN=james");
        X509CertificateHolder x509CertificateHolder = new JcaX509v3CertificateBuilder(subjName,
            new BigInteger(64, new SecureRandom()),
            Date.from(Instant.now()),
            Date.from(Instant.now().plus(365, ChronoUnit.DAYS)),
            subjName, keyPair.getPublic())
            .build(new JcaContentSignerBuilder("SHA256WITHRSA")
                .build(keyPair.getPrivate()));

        X509Certificate mySelfSignedCert = new JcaX509CertificateConverter().getCertificate(
            x509CertificateHolder);

        char[] password = passwordString.toCharArray();

        KeyStore keystore = KeyStore.getInstance(keystoreType);
        keystore.load(null, password);

        KeyStore.PrivateKeyEntry privKeyEntry = new KeyStore.PrivateKeyEntry(keyPair.getPrivate(),
            new Certificate[] {mySelfSignedCert});
        keystore.setEntry("james", privKeyEntry, new KeyStore.PasswordProtection(password));

        storeFile(location, password, keystore);
    }

    private void storeFile(String location, char[] password, KeyStore keystore) throws KeyStoreException, NoSuchAlgorithmException, CertificateException, FileNotFoundException {
        Path keystoreFile = fileSystem.getFile(location).toPath().toAbsolutePath();

        if (!Files.exists(keystoreFile)) {
            try {
                ByteArrayOutputStream serializedKeystore = new ByteArrayOutputStream();
                keystore.store(serializedKeystore, password);
                write(keystoreFile, serializedKeystore.toByteArray());
                LOGGER.info("Generated keystore file: {}", keystoreFile);
            } catch (IOException e) {
                throw new RuntimeException("Error when creating Keystore file: " + keystoreFile, e);
            }
        }
    }

    /**
     * Written aside then renamed: an interrupted write must not leave a partial file, taken for a keystore at next start.
     */
    private static void write(Path file, byte[] content) throws IOException {
        Path temporaryFile = createOwnerOnlyTemporaryFile(file);
        try {
            Files.write(temporaryFile, content);
            // Fails upon a symbolic link to a missing file, which is not replaced
            Files.move(temporaryFile, file);
        } finally {
            Files.deleteIfExists(temporaryFile);
        }
    }

    /**
     * Readable by its owner only where the file system supports POSIX permissions. Elsewhere (Windows), the file gets
     * the access rights of its directory.
     */
    private static Path createOwnerOnlyTemporaryFile(Path file) throws IOException {
        String prefix = file.getFileName().toString();
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return Files.createTempFile(file.getParent(), prefix, ".tmp", PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        }
        return Files.createTempFile(file.getParent(), prefix, ".tmp");
    }
}
