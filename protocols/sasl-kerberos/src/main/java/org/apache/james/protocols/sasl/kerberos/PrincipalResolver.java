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

package org.apache.james.protocols.sasl.kerberos;

import java.util.Optional;

import org.apache.james.core.Username;
import org.apache.james.protocols.api.sasl.KerberosPrincipalLookup;

/**
 * Turns an authenticated Kerberos principal into the James user it logs in as.
 */
@FunctionalInterface
interface PrincipalResolver {
    /**
     * Thrown when the resolution could not complete, as opposed to completing without a user.
     */
    class LookupFailure extends RuntimeException {
        LookupFailure(Throwable cause) {
            super("Kerberos principal lookup failed", cause);
        }
    }

    static PrincipalResolver realmMapping(RealmMapping realmMapping) {
        return realmMapping::resolve;
    }

    /**
     * Matches the full principal on a directory attribute: as the realm is part of the value, a principal of another
     * realm can never match the entry of a user of the same name.
     */
    static PrincipalResolver directory(String attribute, KerberosPrincipalLookup lookup) {
        return principal -> {
            try {
                return lookup.userHolding(attribute, principal.asString());
            } catch (RuntimeException e) {
                throw new LookupFailure(e);
            }
        };
    }

    /**
     * Matches the principal's name, without its realm, on a directory attribute such as uid. A name is only unique
     * within its realm, so principals of any realm but the service's are refused: alice@OTHER.REALM, trusted across
     * realms, must not log in as the alice of our realm. Names of several components are refused too: alice/admin is
     * another principal than alice.
     */
    static PrincipalResolver normalizedDirectory(String attribute, String realm, KerberosPrincipalLookup lookup) {
        return principal -> {
            if (!principal.realm().equals(realm) || principal.components().indexOf('/') >= 0) {
                return Optional.empty();
            }
            try {
                return lookup.userHolding(attribute, principal.components());
            } catch (RuntimeException e) {
                throw new LookupFailure(e);
            }
        };
    }

    /**
     * @return the James user of this principal, empty when it has none
     * @throws IllegalArgumentException when the principal cannot name a James user
     * @throws LookupFailure when the resolution could not complete
     */
    Optional<Username> resolve(CanonicalKerberosPrincipal principal);
}
