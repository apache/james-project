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

package org.apache.james.server.core.configuration;

import java.util.Collection;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.configuration2.ImmutableConfiguration;

import com.google.common.collect.ImmutableSortedSet;
import com.google.common.collect.Streams;

/**
 * Fails the load of a configuration file that references, as <code>${env:NAME}</code>, an environment variable
 * that is not set.
 *
 * commons-configuration leaves such a reference as is: a secret read from the environment would then silently
 * be the literal placeholder. <code>${env:NAME:-default}</code> keeps working, its default being used when NAME
 * is not set.
 *
 * The check runs on load, on raw values, so it covers every key, including those later read through a
 * sub-configuration.
 */
public class EnvironmentVariablesChecker {
    public static class MissingEnvironmentVariablesException extends RuntimeException {
        public MissingEnvironmentVariablesException(String source, Set<String> variables) {
            super(source + " references environment variables that are not set: " + String.join(", ", variables));
        }
    }

    private static final Pattern ENV_REFERENCE = Pattern.compile("\\$\\{env:([^}]*)}");
    private static final String DEFAULT_VALUE_SEPARATOR = ":-";

    public static final EnvironmentVariablesChecker INSTANCE = new EnvironmentVariablesChecker(System::getenv);

    private final Function<String, String> environment;

    private EnvironmentVariablesChecker(Function<String, String> environment) {
        this.environment = environment;
    }

    public void check(ImmutableConfiguration configuration, String source) {
        Set<String> missingVariables = Streams.stream(configuration.getKeys())
            .flatMap(key -> values(configuration.getProperty(key)))
            .flatMap(this::referencedVariablesWithoutDefault)
            .filter(variable -> environment.apply(variable) == null)
            .collect(ImmutableSortedSet.toImmutableSortedSet(String::compareTo));

        if (!missingVariables.isEmpty()) {
            throw new MissingEnvironmentVariablesException(source, missingVariables);
        }
    }

    private Stream<String> values(Object rawValue) {
        if (rawValue instanceof Collection<?> collection) {
            return collection.stream().flatMap(this::values);
        }
        if (rawValue instanceof String value) {
            return Stream.of(value);
        }
        return Stream.empty();
    }

    private Stream<String> referencedVariablesWithoutDefault(String value) {
        return ENV_REFERENCE.matcher(value).results()
            .map(result -> result.group(1))
            .filter(reference -> !reference.contains(DEFAULT_VALUE_SEPARATOR));
    }
}
