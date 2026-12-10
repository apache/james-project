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

package org.apache.james.blob.aes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import org.junit.jupiter.api.Test;

class SizeLimitedInputStreamTest {
    private static final byte[] CONTENT = "0123456789".getBytes();

    @Test
    void shouldReturnContentWhenWithinLimit() throws IOException {
        InputStream testee = new SizeLimitedInputStream(new ByteArrayInputStream(CONTENT), CONTENT.length);

        assertThat(testee.readAllBytes()).isEqualTo(CONTENT);
    }

    @Test
    void shouldFailRatherThanTruncateWhenExceedingLimit() {
        InputStream testee = new SizeLimitedInputStream(new ByteArrayInputStream(CONTENT), CONTENT.length - 1);

        assertThatThrownBy(testee::readAllBytes)
            .isInstanceOf(IOException.class)
            .hasMessageContaining("maximum blob size");
    }

    @Test
    void singleByteReadsShouldFailWhenExceedingLimit() throws IOException {
        InputStream testee = new SizeLimitedInputStream(new ByteArrayInputStream(CONTENT), 2);
        testee.read();
        testee.read();

        assertThatThrownBy(testee::read)
            .isInstanceOf(IOException.class);
    }

    @Test
    void shouldRejectNonPositiveLimit() {
        assertThatThrownBy(() -> new SizeLimitedInputStream(new ByteArrayInputStream(CONTENT), 0))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
