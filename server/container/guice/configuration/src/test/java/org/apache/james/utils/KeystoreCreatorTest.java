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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyStore;

import org.apache.james.filesystem.api.FileSystem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KeystoreCreatorTest {
    private static final String PASSWORD = "secret";

    @TempDir
    Path directory;

    private Path keystoreFile;
    private KeystoreCreator testee;

    @BeforeEach
    void setUp() {
        keystoreFile = directory.resolve("keystore");
        testee = new KeystoreCreator(new FileSystem() {
            @Override
            public InputStream getResource(String url) {
                throw new UnsupportedOperationException();
            }

            @Override
            public File getFile(String fileURL) {
                return directory.resolve(fileURL).toFile();
            }

            @Override
            public File getBasedir() {
                return directory.toFile();
            }
        });
    }

    @Test
    void generatedKeystoreShouldBeLoadableAndOwnerOnly() throws Exception {
        testee.generateKeystore("keystore", PASSWORD, "PKCS12");

        assertThat(KeyStore.getInstance(keystoreFile.toFile(), PASSWORD.toCharArray()).isKeyEntry("james")).isTrue();
        assertThat(Files.getPosixFilePermissions(keystoreFile))
            .containsOnly(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        assertThat(directory).isDirectoryNotContaining("glob:**.tmp");
    }

    @Test
    void existingKeystoreShouldBeKept() throws Exception {
        Files.writeString(keystoreFile, "existing");

        testee.generateKeystore("keystore", PASSWORD, "PKCS12");

        assertThat(keystoreFile).hasContent("existing");
    }

    @Test
    void linkedKeystoreShouldBeKept() throws Exception {
        Path target = directory.resolve("target");
        Files.writeString(target, "existing");
        Files.createSymbolicLink(keystoreFile, target);

        testee.generateKeystore("keystore", PASSWORD, "PKCS12");

        assertThat(target).hasContent("existing");
    }

    @Test
    void symbolicLinkToAMissingFileShouldBeRejected() throws Exception {
        Path target = directory.resolve("target");
        Files.createSymbolicLink(keystoreFile, target);

        assertThatThrownBy(() -> testee.generateKeystore("keystore", PASSWORD, "PKCS12"))
            .hasMessageContaining("Error when creating Keystore file");
        assertThat(target).doesNotExist();
        assertThat(directory).isDirectoryNotContaining("glob:**.tmp");
    }
}
