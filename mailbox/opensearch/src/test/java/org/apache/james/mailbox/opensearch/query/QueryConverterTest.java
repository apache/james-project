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

package org.apache.james.mailbox.opensearch.query;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.james.mailbox.model.SearchQuery;
import org.apache.james.mailbox.model.TestId;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch._types.query_dsl.Query;

import com.google.common.collect.ImmutableList;

class QueryConverterTest {
    private final QueryConverter testee = new QueryConverter(new DefaultCriterionConverter());

    @Test
    void fromShouldMatchNothingWhenNoMailbox() {
        Query query = testee.from(ImmutableList.of(), SearchQuery.of(SearchQuery.all()));

        assertThat(query.bool().filter())
            .anySatisfy(filter -> assertThat(filter.isMatchNone()).isTrue());
    }

    @Test
    void fromShouldFilterOnTheGivenMailboxes() {
        Query query = testee.from(ImmutableList.of(TestId.of(42)), SearchQuery.of(SearchQuery.all()));

        assertThat(query.bool().filter())
            .anySatisfy(filter -> assertThat(filter.isTerms()).isTrue())
            .noneSatisfy(filter -> assertThat(filter.isMatchNone()).isTrue());
    }
}
