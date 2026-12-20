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

package org.apache.james.jmap.mime4j;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.apache.james.mime4j.dom.Entity;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.message.BodyPartBuilder;
import org.apache.james.mime4j.message.DefaultMessageWriter;
import org.apache.james.mime4j.message.MultipartBuilder;
import org.junit.jupiter.api.Test;

class SizeUtilsTest {
    private static Message nested(int depth) throws Exception {
        BodyPartBuilder part = BodyPartBuilder.create().setBody("content", StandardCharsets.UTF_8);
        for (int i = 0; i < depth; i++) {
            part = BodyPartBuilder.create()
                .setBody(MultipartBuilder.create("mixed")
                    .setPreamble("preamble")
                    .addBodyPart(part)
                    .addBodyPart(BodyPartBuilder.create().setBody("sibling " + i, StandardCharsets.UTF_8))
                    .build());
        }
        return Message.Builder.of()
            .setSubject("nested")
            .setBody(MultipartBuilder.create("mixed").addBodyPart(part).build())
            .build();
    }

    @Test
    void sizeOfShouldBeTheSizeOfTheWrittenBody() throws Exception {
        Message message = nested(20);

        ByteArrayOutputStream header = new ByteArrayOutputStream();
        new DefaultMessageWriter().writeHeader(message.getHeader(), header);

        assertThat(SizeUtils.sizeOf((Entity) message))
            .isEqualTo(DefaultMessageWriter.asBytes(message).length - header.size());
    }

    @Test
    void sizeOfShouldNotExhaustTheStackOnDeeplyNestedParts() throws Exception {
        Message message = nested(100_000);

        assertThat(SizeUtils.sizeOf((Entity) message)).isPositive();
    }
}
