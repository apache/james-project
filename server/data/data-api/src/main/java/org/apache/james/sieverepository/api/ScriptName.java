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

package org.apache.james.sieverepository.api;

import java.util.Objects;

import com.google.common.base.CharMatcher;
import com.google.common.base.MoreObjects;

public class ScriptName {
    private static final char LINE_SEPARATOR = 0x2028;
    private static final char PARAGRAPH_SEPARATOR = 0x2029;
    private static final CharMatcher PROHIBITED_CHARACTERS = CharMatcher.javaIsoControl()
        .or(CharMatcher.is(LINE_SEPARATOR))
        .or(CharMatcher.is(PARAGRAPH_SEPARATOR));

    private final String value;

    public ScriptName(String value) {
        this.value = value;
    }

    public String getValue() {
        return value;
    }

    /**
     * RFC 5804 section 1.6: control characters, line and paragraph separators are prohibited. To be checked upon naming
     * a script only: scripts already stored under such a name can still be read, renamed and deleted.
     */
    public boolean hasProhibitedCharacters() {
        return PROHIBITED_CHARACTERS.matchesAnyOf(value);
    }

    @Override
    public final boolean equals(Object o) {
        if (o instanceof ScriptName) {
            ScriptName that = (ScriptName) o;

            return Objects.equals(this.value, that.value);
        }
        return false;
    }

    @Override
    public final int hashCode() {
        return Objects.hash(value);
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
            .add("value", value)
            .toString();
    }
}
