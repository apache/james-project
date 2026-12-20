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

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.Deque;

import org.apache.james.mime4j.dom.Body;
import org.apache.james.mime4j.dom.Entity;
import org.apache.james.mime4j.dom.Header;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.dom.Multipart;
import org.apache.james.mime4j.dom.SingleBody;
import org.apache.james.mime4j.dom.field.ContentTypeField;
import org.apache.james.mime4j.dom.field.FieldName;
import org.apache.james.mime4j.message.BodyPart;
import org.apache.james.mime4j.message.DefaultMessageWriter;
import org.apache.james.mime4j.message.MessageImpl;
import org.apache.james.mime4j.message.MultipartImpl;
import org.apache.james.mime4j.util.ByteSequence;
import org.apache.james.mime4j.util.ContentUtil;

import com.google.common.io.CountingOutputStream;

public class SizeUtils {
    public static long sizeOf(Entity entity) throws IOException {
        if (entity instanceof BodyPart || entity instanceof MessageImpl) {
            return sizeOf(entity.getBody());
        }
        CountingOutputStream countingOutputStream = new CountingOutputStream(OutputStream.nullOutputStream());
        DefaultMessageWriter defaultMessageWriter = new DefaultMessageWriter();
        defaultMessageWriter.writeEntity(entity, countingOutputStream);
        return countingOutputStream.getCount();
    }

    public static long sizeOf(Header header) throws IOException {
        CountingOutputStream countingOutputStream = new CountingOutputStream(OutputStream.nullOutputStream());
        DefaultMessageWriter defaultMessageWriter = new DefaultMessageWriter();
        defaultMessageWriter.writeHeader(header, countingOutputStream);
        return countingOutputStream.getCount();
    }

    // The sizes of the nested bodies are summed with an explicit stack: the nesting of a received mail is not bounded
    public static long sizeOf(Body body) throws IOException {
        long result = 0;
        Deque<Body> toVisit = new ArrayDeque<>();
        toVisit.push(body);
        while (!toVisit.isEmpty()) {
            Body current = toVisit.pop();
            if (current instanceof FakeBinaryBody fakeBinaryBody) {
                result += fakeBinaryBody.getSize();
            } else if (current instanceof SingleBody singleBody) {
                result += singleBody.size();
            } else if (current instanceof Multipart multipart) {
                result += sizeOfMultipartFraming(multipart);
                for (Entity bodyPart : multipart.getBodyParts()) {
                    if (bodyPart instanceof BodyPart || bodyPart instanceof MessageImpl) {
                        toVisit.push(bodyPart.getBody());
                    } else {
                        result += sizeOf(bodyPart);
                    }
                }
            } else if (current instanceof Message message) {
                result += sizeOf(message.getHeader());
                toVisit.push(message.getBody());
            } else {
                CountingOutputStream countingOutputStream = new CountingOutputStream(OutputStream.nullOutputStream());
                DefaultMessageWriter defaultMessageWriter = new DefaultMessageWriter();
                defaultMessageWriter.writeBody(current, countingOutputStream);
                result += countingOutputStream.getCount();
            }
        }
        return result;
    }

    public static long sizeOfMultipart(Multipart multipart) throws IOException {
        return sizeOf(multipart);
    }

    // Inspired from DefaultMessageWriter: the multipart without the bodies of its parts
    private static long sizeOfMultipartFraming(Multipart multipart) throws IOException {
        long result = 0;
        ContentTypeField contentType = getContentType(multipart);

        ByteSequence boundary = getBoundary(contentType);

        ByteSequence preamble;
        ByteSequence epilogue;
        if (multipart instanceof MultipartImpl) {
            preamble = ((MultipartImpl) multipart).getPreambleRaw();
            epilogue = ((MultipartImpl) multipart).getEpilogueRaw();
        } else {
            preamble = multipart.getPreamble() != null ? ContentUtil.encode(multipart.getPreamble()) : null;
            epilogue = multipart.getEpilogue() != null ? ContentUtil.encode(multipart.getEpilogue()) : null;
        }
        if (preamble != null) {
            result += preamble.length() + 2;
        }

        for (Entity bodyPart : multipart.getBodyParts()) {
            result += 2 + boundary.length() + 2; // -- boudary CRLF
            result += sizeOf(bodyPart.getHeader());
            result += 2; // CRLF
        }

        result += 2 + boundary.length() + 2 + 2; // -- boudary -- CRLF
        if (epilogue != null) {
            result += epilogue.length();
        }
        return result;
    }


    // Taken from DefaultMessageWriter
    private static ContentTypeField getContentType(Multipart multipart) {
        Entity parent = multipart.getParent();
        if (parent == null) {
            throw new IllegalArgumentException("Missing parent entity in multipart");
        }

        Header header = parent.getHeader();
        if (header == null) {
            throw new IllegalArgumentException("Missing header in parent entity");
        }

        ContentTypeField contentType = (ContentTypeField) header
            .getField(FieldName.CONTENT_TYPE_LOWERCASE);
        if (contentType == null) {
            throw new IllegalArgumentException("Content-Type field not specified");
        }

        return contentType;
    }

    // Taken from DefaultMessageWriter
    private static ByteSequence getBoundary(ContentTypeField contentType) {
        String boundary = contentType.getBoundary();
        if (boundary == null) {
            throw new IllegalArgumentException("Multipart boundary not specified. Mime-Type: " + contentType.getMimeType() + ", Raw: " + contentType.toString());
        }
        return ContentUtil.encode(boundary);
    }
}
