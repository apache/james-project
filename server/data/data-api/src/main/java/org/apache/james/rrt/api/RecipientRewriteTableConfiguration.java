/****************************************************************
 * Licensed to the Apache Software Foundation (ASF) under one   *
 * or more contributor license agreements.  See the NOTICE file *
 * distributed with this work for additional information        *
 * regarding copyright ownership.  The ASF licenses this file   *
 * to you under the Apache License, Version 2.0 (the            *
 * "License"); you may not use this file except in compliance   *
 * with the License.  You may obtain a copy of the License at   *
 *                                                              *
 * http://www.apache.org/licenses/LICENSE-2.0                   *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY       *
 * KIND, either express or implied.  See the License for the    *
 * specific language governing permissions and limitations      *
 * under the License.                                           *
 ***************************************************************/

package org.apache.james.rrt.api;

import java.util.Objects;

import org.apache.commons.configuration2.HierarchicalConfiguration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.commons.configuration2.tree.ImmutableNode;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.MoreObjects;
import com.google.common.base.Preconditions;

public class RecipientRewriteTableConfiguration {

    public static final boolean RECURSIVE_MAPPING_ENABLED = true;
    public static final int DEFAULT_ENABLED_MAPPING_LIMIT = 10;
    public static final int DISABLED_MAPPING_LIMIT = 0;
    public static final int UNLIMITED_SENDERS_MAX_LOOKUPS = Integer.MAX_VALUE;

    public static final RecipientRewriteTableConfiguration DEFAULT_ENABLED = new RecipientRewriteTableConfiguration(RECURSIVE_MAPPING_ENABLED, DEFAULT_ENABLED_MAPPING_LIMIT);
    public static final RecipientRewriteTableConfiguration DISABLED = new RecipientRewriteTableConfiguration(!RECURSIVE_MAPPING_ENABLED, DISABLED_MAPPING_LIMIT);

    // The maximum mappings which will process before throwing exception
    private final int mappingLimit;

    private final boolean recursive;

    // The maximum number of lookups performed in order to list the addresses a user can send from, or to check one of them
    private final int sendersMaxLookups;

    @VisibleForTesting
    public RecipientRewriteTableConfiguration(boolean recursive, int mappingLimit) {
        this(recursive, mappingLimit, UNLIMITED_SENDERS_MAX_LOOKUPS);
    }

    @VisibleForTesting
    public RecipientRewriteTableConfiguration(boolean recursive, int mappingLimit, int sendersMaxLookups) {
        Preconditions.checkArgument(mappingLimit == 0 || recursive, "mappingLimit can not be different than 0 when recursive mode is disabled");
        this.recursive = recursive;
        this.mappingLimit = mappingLimit;
        this.sendersMaxLookups = sendersMaxLookups;
    }

    public static RecipientRewriteTableConfiguration fromConfiguration(HierarchicalConfiguration<ImmutableNode> config) throws ConfigurationException {
        boolean recursive = config.getBoolean("recursiveMapping", RECURSIVE_MAPPING_ENABLED);
        int mappingLimit;
        if (recursive) {
            mappingLimit = config.getInt("mappingLimit", DEFAULT_ENABLED_MAPPING_LIMIT);
            checkMappingLimit(mappingLimit);
        } else {
            mappingLimit = DISABLED_MAPPING_LIMIT;
        }
        int sendersMaxLookups = config.getInt("sendersMaxLookups", UNLIMITED_SENDERS_MAX_LOOKUPS);
        if (sendersMaxLookups < 1) {
            throw new ConfigurationException("The minimum sendersMaxLookups is 1");
        }
        return new RecipientRewriteTableConfiguration(recursive, mappingLimit, sendersMaxLookups);
    }

    private static void checkMappingLimit(int mappingLimit) throws ConfigurationException {
        if (mappingLimit < 1) {
            throw new ConfigurationException("The minimum mappingLimit is 1");
        }
    }

    public int getMappingLimit() {
        return mappingLimit;
    }

    public boolean isRecursive() {
        return recursive;
    }

    public int getSendersMaxLookups() {
        return sendersMaxLookups;
    }

    @Override
    public final boolean equals(Object other) {
        if (other instanceof RecipientRewriteTableConfiguration) {
            RecipientRewriteTableConfiguration that = (RecipientRewriteTableConfiguration) other;
            return Objects.equals(mappingLimit, that.mappingLimit)
                && Objects.equals(recursive, that.recursive)
                && Objects.equals(sendersMaxLookups, that.sendersMaxLookups);
        }

        return false;
    }

    @Override
    public final int hashCode() {
        return Objects.hash(mappingLimit, recursive, sendersMaxLookups);
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
            .add("mappingLimit", mappingLimit)
            .add("recursive", recursive)
            .add("sendersMaxLookups", sendersMaxLookups)
            .toString();
    }
}
