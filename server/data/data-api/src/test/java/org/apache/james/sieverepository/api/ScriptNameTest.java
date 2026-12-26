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

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import nl.jqno.equalsverifier.EqualsVerifier;

public class ScriptNameTest {
    @Test
    public void shouldMatchBeanContract() {
        EqualsVerifier.forClass(ScriptName.class)
            .verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {0x00, 0x09, 0x0A, 0x0D, 0x1F, 0x7F, 0x80, 0x9F, 0x2028, 0x2029})
    void prohibitedCharactersShouldBeDetected(int character) {
        assertThat(new ScriptName("a" + Character.toString(character) + "b").hasProhibitedCharacters()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "script", "my script", "a\"b\\c", "été"})
    void otherCharactersShouldBeAllowed(String name) {
        assertThat(new ScriptName(name).hasProhibitedCharacters()).isFalse();
    }
}
