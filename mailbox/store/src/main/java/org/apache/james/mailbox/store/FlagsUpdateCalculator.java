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

package org.apache.james.mailbox.store;

import java.util.Collection;

import jakarta.mail.Flags;

import org.apache.james.mailbox.MessageManager;
import org.apache.james.mailbox.exception.TooManyUserFlagsException;

import reactor.core.publisher.Mono;

public class FlagsUpdateCalculator {

    private final Flags providedFlags;
    private final MessageManager.FlagsUpdateMode mode;

    public FlagsUpdateCalculator(Flags providedFlags, MessageManager.FlagsUpdateMode mode) {
        this.providedFlags = providedFlags;
        this.mode = mode;
    }

    public Flags buildNewFlags(Flags oldFlags) {
        Flags updatedFlags = new Flags(oldFlags);
        switch (mode) {
        case REPLACE:
            return new Flags(providedFlags);
        case ADD:
            updatedFlags.add(providedFlags);
            break;
        case REMOVE:
            updatedFlags.remove(providedFlags);
            break;
        }
        return updatedFlags;
    }

    /**
     * Rejects the update when it would add user flags to a message beyond
     * {@link TooManyUserFlagsException#MAX_USER_FLAGS_PER_MESSAGE} or beyond
     * {@link TooManyUserFlagsException#MAX_USER_FLAGS_TOTAL_SIZE} bytes of user flags.
     *
     * Mappers are expected to validate every message of an update before writing any of them.
     */
    public void validateUserFlagsLimit(Flags oldFlags) throws TooManyUserFlagsException {
        if (mayAddUserFlags()) {
            TooManyUserFlagsException.validate(oldFlags, buildNewFlags(oldFlags));
        }
    }

    public void validateUserFlagsLimit(Collection<Flags> oldFlags) throws TooManyUserFlagsException {
        for (Flags flags : oldFlags) {
            validateUserFlagsLimit(flags);
        }
    }

    public Mono<Void> validateUserFlagsLimitReactive(Collection<Flags> oldFlags) {
        try {
            validateUserFlagsLimit(oldFlags);
            return Mono.empty();
        } catch (TooManyUserFlagsException e) {
            return Mono.error(e);
        }
    }

    /**
     * @return false when the update can not add any user flag, so that callers can skip validating the stored flags
     */
    public boolean mayAddUserFlags() {
        return mode != MessageManager.FlagsUpdateMode.REMOVE && providedFlags.getUserFlags().length > 0;
    }

    public Flags providedFlags() {
        return providedFlags;
    }

    public MessageManager.FlagsUpdateMode getMode() {
        return mode;
    }
}
