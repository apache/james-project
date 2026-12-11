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

package org.apache.james.protocols.api.sasl;

import java.util.Optional;

import org.apache.james.core.Username;

/**
 * Finds the James user that a directory associates with a Kerberos principal, for the GSSAPI SASL mechanism
 * (protocols-sasl-kerberos) when {@code auth.gssapi.ldapPrincipalAttribute} is configured, instead of its static realm
 * mapping. Implemented by the LDAP users repository.
 */
@FunctionalInterface
public interface KerberosPrincipalLookup {
    /**
     * @param attribute the directory attribute holding full Kerberos principals, e.g. {@code krbPrincipalName}
     * @param principal the full canonical client principal, e.g. {@code alice@EXAMPLE.COM}
     * @return the user of the single entry holding this exact principal. Empty when no entry holds it, when several
     *         do, or when that entry is not allowed to log in.
     * @throws RuntimeException when the directory cannot answer: the authentication then fails as a server error,
     *         never as an unknown user
     */
    Optional<Username> userHolding(String attribute, String principal);
}
