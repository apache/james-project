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
 
package org.apache.james.transport.matchers.utils;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import jakarta.mail.MessagingException;
import jakarta.mail.Part;

import org.apache.james.mime4j.codec.DecodeMonitor;
import org.apache.james.mime4j.dom.field.ContentDispositionField;
import org.apache.james.mime4j.dom.field.ContentTypeField;
import org.apache.james.mime4j.field.ContentDispositionFieldLenientImpl;
import org.apache.james.mime4j.field.ContentTypeFieldLenientImpl;
import org.apache.james.mime4j.stream.RawField;
import org.apache.james.mime4j.util.MimeParameterMapping;
import org.apache.james.mime4j.util.MimeUtil;

/**
 * The file names a part declares: the <code>filename</code> of its Content-Disposition, and the <code>name</code> of its
 * Content-Type. They can differ, and mail clients do not all use the same one.
 */
public class PartFileNames {
    /**
     * @return the name of the Content-Disposition then the one of the Content-Type, for those declared, without duplicates.
     * Their encoded words are not decoded.
     */
    public static List<String> declaredBy(Part part) throws MessagingException {
        return Stream.of(contentDispositionFileName(part), contentTypeName(part))
            .flatMap(Optional::stream)
            .distinct()
            .toList();
    }

    /**
     * Unlike {@link Part#getDisposition()}, does not fail on a malformed field.
     */
    public static boolean hasAttachmentDisposition(Part part) throws MessagingException {
        return contentDisposition(part)
            .map(ContentDispositionField::getDispositionType)
            .filter(Part.ATTACHMENT::equalsIgnoreCase)
            .isPresent();
    }

    private static Optional<String> contentDispositionFileName(Part part) throws MessagingException {
        return contentDisposition(part)
            .map(ContentDispositionField::getFilename);
    }

    private static Optional<ContentDispositionField> contentDisposition(Part part) throws MessagingException {
        return Optional.ofNullable(part.getHeader("Content-Disposition"))
            .map(headers -> headers[0])
            .map(value -> new RawField("Content-Disposition", MimeUtil.unfold(value)))
            .map(raw -> ContentDispositionFieldLenientImpl.PARSER.parse(raw, DecodeMonitor.SILENT));
    }

    private static Optional<String> contentTypeName(Part part) throws MessagingException {
        return Optional.ofNullable(part.getHeader("Content-Type"))
            .map(headers -> headers[0])
            .map(value -> new RawField("Content-Type", MimeUtil.unfold(value)))
            .map(raw -> ContentTypeFieldLenientImpl.PARSER.parse(raw, DecodeMonitor.SILENT))
            .flatMap(PartFileNames::contentTypeName);
    }

    private static Optional<String> contentTypeName(ContentTypeField field) {
        Comparator<Map.Entry<String, String>> comparingName = Comparator.comparing(entry -> parameterName(entry.getKey()));
        Comparator<Map.Entry<String, String>> comparingPartNumbers = Comparator.comparingInt(entry -> partNumber(entry.getKey()));

        MimeParameterMapping mimeParameterMapping = new MimeParameterMapping();
        field.getParameters().entrySet().stream()
            .sorted(comparingName.thenComparing(comparingPartNumbers))
            .forEach(entry -> mimeParameterMapping.addParameter(entry.getKey(), entry.getValue()));
        return Optional.ofNullable(mimeParameterMapping.get("name"));
    }

    private static String parameterName(String name) {
        int separatorPosition = name.indexOf('*');
        if (separatorPosition > 0) {
            return name.substring(0, separatorPosition);
        }
        return name;
    }

    private static int partNumber(String name) {
        int separatorPosition = name.indexOf('*');
        if (separatorPosition > 0) {
            try {
                return Integer.parseInt(parameterName(name.substring(separatorPosition + 1)));
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }
}
