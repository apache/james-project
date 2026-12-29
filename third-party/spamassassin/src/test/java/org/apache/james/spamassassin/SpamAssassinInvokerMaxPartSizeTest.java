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

package org.apache.james.spamassassin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.apache.commons.io.IOUtils;
import org.apache.james.core.Username;
import org.apache.james.metrics.tests.RecordingMetricFactory;
import org.apache.james.util.Host;
import org.apache.james.util.Size;
import org.junit.jupiter.api.Test;

import com.github.fge.lambdas.Throwing;

class SpamAssassinInvokerMaxPartSizeTest {
    private static final Username USERNAME = Username.of("any@james");

    @Test
    void partsOfLearnedMessageShouldBeTruncatedToTheMaxSize() throws Exception {
        assertThat(submittedUponLearning("0123456789", Optional.of(Size.parse("4"))))
            .contains("Content-length: 4\r\n")
            .endsWith("\r\n\r\n0123");
    }

    @Test
    void learnedMessageShouldBeFullySubmittedByDefault() throws Exception {
        assertThat(submittedUponLearning("0123456789", Optional.empty()))
            .contains("Content-length: 10\r\n")
            .endsWith("\r\n\r\n0123456789");
    }

    private String submittedUponLearning(String message, Optional<Size> maxPartSize) throws Exception {
        try (ServerSocket spamd = new ServerSocket(0)) {
            CompletableFuture<String> submitted = CompletableFuture.supplyAsync(Throwing.supplier(() -> {
                try (Socket client = spamd.accept()) {
                    return IOUtils.toString(client.getInputStream(), StandardCharsets.US_ASCII);
                }
            }));

            new SpamAssassinInvoker(new RecordingMetricFactory(), new SpamAssassinConfiguration(Host.from("localhost", spamd.getLocalPort()), maxPartSize))
                .learnAsSpam(new ByteArrayInputStream(message.getBytes(StandardCharsets.US_ASCII)), USERNAME);

            return submitted.get(10, TimeUnit.SECONDS);
        }
    }
}
