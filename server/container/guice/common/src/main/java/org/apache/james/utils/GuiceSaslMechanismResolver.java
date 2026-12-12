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

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.function.Function;
import java.util.stream.Collectors;

import jakarta.inject.Inject;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.commons.configuration2.tree.ImmutableNode;
import org.apache.james.protocols.api.sasl.SaslMechanism;
import org.apache.james.protocols.api.sasl.SaslMechanismFactory;
import org.apache.james.util.lambdas.Throwing;

import com.google.common.collect.ImmutableList;

public class GuiceSaslMechanismResolver {
    private static final NamingScheme SASL_FACTORY_NAMING_SCHEME =
        new NamingScheme.OptionalPackagePrefix(PackageName.of("org.apache.james.protocols.sasl"));

    private final GuiceLoader.InvocationPerformer<SaslMechanismFactory> factoryLoader;

    @Inject
    public GuiceSaslMechanismResolver(GuiceLoader guiceLoader) {
        this.factoryLoader = guiceLoader.withNamingSheme(SASL_FACTORY_NAMING_SCHEME);
    }

    public ImmutableList<SaslMechanism> resolve(Collection<String> configuredFactoryClassNames,
                                                ImmutableList<SaslMechanismFactory> enabledDefaultFactories,
                                                HierarchicalConfiguration<ImmutableNode> serverConfiguration) throws ConfigurationException {
        try {
            ImmutableList<SaslMechanismFactory> factories = configuredFactoryClassNames.isEmpty()
                ? enabledDefaultFactories
                : configuredFactoryClassNames.stream()
                    .map(Throwing.function(className -> resolveConfiguredFactory(className, enabledDefaultFactories)))
                    .collect(ImmutableList.toImmutableList());

            return factories.stream()
                .map(Throwing.function(factory -> factory.create(serverConfiguration)))
                .collect(Collectors.toMap(
                    mechanism -> normalize(mechanism.name()),
                    Function.identity(),
                    (first, second) -> first,
                    LinkedHashMap::new))
                .values()
                .stream()
                .collect(ImmutableList.toImmutableList());
        } catch (RuntimeException e) {
            if (e.getCause() instanceof ConfigurationException configurationException) {
                throw configurationException;
            }
            throw e;
        }
    }

    private SaslMechanismFactory resolveConfiguredFactory(String className, ImmutableList<SaslMechanismFactory> enabledDefaultFactories) throws ConfigurationException {
        return enabledDefaultFactories.stream()
            .filter(factory -> matchesCanonicalName(className, factory) || matchesSimpleName(className, factory))
            .findFirst()
            .orElseGet(Throwing.supplier(() -> instantiateFactory(className)));
    }

    private boolean matchesCanonicalName(String className, SaslMechanismFactory factory) {
        return className.equals(factory.getClass().getCanonicalName());
    }

    private boolean matchesSimpleName(String className, SaslMechanismFactory factory) {
        return !className.contains(".")
            && className.equals(factory.getClass().getSimpleName());
    }

    private SaslMechanismFactory instantiateFactory(String className) throws ConfigurationException {
        try {
            return factoryLoader.instantiate(new ClassName(className));
        } catch (ClassNotFoundException | RuntimeException e) {
            throw new ConfigurationException("Can not load SASL mechanism factory " + className, e);
        }
    }

    private String normalize(String mechanismName) {
        return mechanismName.toUpperCase(Locale.US);
    }
}
