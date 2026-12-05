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

package org.apache.james.transport.util;

import java.util.Optional;

import com.google.common.base.CharMatcher;

public class MimeFileNames {
    public static final String NO_SUBJECT = "No Subject";

    /**
     * The decoded Subject may hold line breaks or other control characters, that would end up in the header block of
     * the part using it as a file name: replace them by spaces.
     */
    public static String fromSubject(String subject) {
        String fileName = Optional.ofNullable(subject)
            .map(value -> CharMatcher.javaIsoControl().replaceFrom(value, ' ').trim())
            .orElse("");
        if (fileName.isEmpty()) {
            return NO_SUBJECT;
        }
        return fileName;
    }
}
