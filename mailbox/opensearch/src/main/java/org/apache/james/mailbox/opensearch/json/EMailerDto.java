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

package org.apache.james.mailbox.opensearch.json;

import java.util.Comparator;
import java.util.Optional;

import org.apache.james.mailbox.store.search.mime.EMailer;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.common.collect.ComparisonChain;

public record EMailerDto(@JsonProperty(JsonMessageConstants.EMailer.NAME) Optional<String> name,
                         @JsonProperty(JsonMessageConstants.EMailer.ADDRESS) String address,
                         @JsonProperty(JsonMessageConstants.EMailer.DOMAIN) String domain) implements Comparable<EMailerDto> {
    private static final Comparator<String> NULLS_FIRST = Comparator.nullsFirst(Comparator.naturalOrder());

    public static EMailerDto from(EMailer emailer) {
        return new EMailerDto(emailer.getName(), emailer.getAddress(), emailer.getDomain());
    }

    @Override
    public int compareTo(EMailerDto other) {
        return ComparisonChain.start()
            .compare(address, other.address, NULLS_FIRST)
            .compare(name.orElse(null), other.name.orElse(null), NULLS_FIRST)
            .compare(domain, other.domain, NULLS_FIRST)
            .result();
    }
}
