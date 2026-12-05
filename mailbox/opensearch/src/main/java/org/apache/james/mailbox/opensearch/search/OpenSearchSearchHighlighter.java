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

package org.apache.james.mailbox.opensearch.search;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.apache.james.mailbox.MailboxSession;
import org.apache.james.mailbox.model.MailboxId;
import org.apache.james.mailbox.model.MessageId;
import org.apache.james.mailbox.model.MultimailboxesSearchQuery;
import org.apache.james.mailbox.model.SearchQuery;
import org.apache.james.mailbox.opensearch.json.JsonMessageConstants;
import org.apache.james.mailbox.searchhighligt.SearchHighlighter;
import org.apache.james.mailbox.searchhighligt.SearchSnippet;
import org.apache.james.mailbox.store.StoreMailboxManager;
import org.opensearch.client.opensearch.core.search.Hit;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.collect.ImmutableList;

import reactor.core.publisher.Flux;

public class OpenSearchSearchHighlighter implements SearchHighlighter {
    public static final String ATTACHMENT_TEXT_CONTENT_FIELD = JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.TEXT_CONTENT;
    public static final String ATTACHMENT_FILENAME_FIELD = JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.FILENAME;
    public static final List<String> SNIPPET_FIELDS = List.of(
        JsonMessageConstants.MESSAGE_ID,
        JsonMessageConstants.SUBJECT,
        JsonMessageConstants.TEXT_BODY,
        ATTACHMENT_TEXT_CONTENT_FIELD,
        ATTACHMENT_FILENAME_FIELD);

    private final OpenSearchSearcher openSearchSearcher;
    private final StoreMailboxManager storeMailboxManager;
    private final MessageId.Factory messageIdFactory;

    @Inject
    @Singleton
    public OpenSearchSearchHighlighter(OpenSearchSearcher openSearchSearcher, StoreMailboxManager storeMailboxManager, MessageId.Factory messageIdFactory) {
        this.openSearchSearcher = openSearchSearcher;
        this.storeMailboxManager = storeMailboxManager;
        this.messageIdFactory = messageIdFactory;
    }

    @Override
    public Flux<SearchSnippet> highlightSearch(List<MessageId> messageIds, MultimailboxesSearchQuery expression, MailboxSession session) {
        if (messageIds.isEmpty() || expression.getSearchQuery().getCriteria().isEmpty()) {
            return Flux.empty();
        }

        return storeMailboxManager.getInMailboxIds(expression, session)
            .collectList()
            .flatMapMany(mailboxIds -> {
                if (mailboxIds.isEmpty()) {
                    return Flux.empty();
                }
                return highlightSearch(mailboxIds, restrictToMessageIds(expression.getSearchQuery(), messageIds));
            })
            .filter(searchSnippet -> messageIds.contains(searchSnippet.messageId()))
            // A message in several mailboxes yields one hit per mailbox
            .distinct(SearchSnippet::messageId);
    }

    private SearchQuery restrictToMessageIds(SearchQuery query, List<MessageId> messageIds) {
        SearchQuery.Criterion messageIdsCriterion = new SearchQuery.ConjunctionCriterion(SearchQuery.Conjunction.OR,
            messageIds.stream()
                .map(SearchQuery::hasMessageId)
                .collect(ImmutableList.toImmutableList()));
        return SearchQuery.builder()
            .andCriteria(query.getCriteria())
            .andCriteria(messageIdsCriterion)
            .sorts(query.getSorts())
            .addRecentMessageUids(query.getRecentMessageUids())
            .collapseThreads(query.shouldCollapseThreads())
            .build();
    }

    private Flux<SearchSnippet> highlightSearch(List<MailboxId> mailboxIds, SearchQuery query) {
        // No limit: the query is restricted to the requested messages, which can each yield several hits
        return openSearchSearcher.search(mailboxIds, query, Optional.empty(), SNIPPET_FIELDS, OpenSearchSearcher.SEARCH_HIGHLIGHT)
            .map(this::buildSearchSnippet);
    }

    private SearchSnippet buildSearchSnippet(Hit<ObjectNode> searchResult) {
        MessageId messageId  = Optional.ofNullable(searchResult.fields().get(JsonMessageConstants.MESSAGE_ID))
            .map(jsonData -> jsonData.toJson().asJsonArray().getString(0))
            .map(messageIdFactory::fromString)
            .orElseThrow(() -> new IllegalStateException("Can not extract MessageID for search result: " + searchResult.id()));

        Map<String, List<String>> highlightHit = searchResult.highlight();

        Optional<String> highlightedSubject =  Optional.ofNullable(highlightHit.get(JsonMessageConstants.SUBJECT))
            .map(List::getFirst);
        Optional<String> highlightedTextBody = Optional.ofNullable(highlightHit.get(JsonMessageConstants.TEXT_BODY))
            .or(() -> Optional.ofNullable(highlightHit.get(JsonMessageConstants.HTML_BODY)))
            .or(() -> Optional.ofNullable(highlightHit.get(ATTACHMENT_TEXT_CONTENT_FIELD)))
            .or(() -> Optional.ofNullable(highlightHit.get(ATTACHMENT_FILENAME_FIELD)))
            .map(List::getFirst);

        return new SearchSnippet(messageId, highlightedSubject, highlightedTextBody);
    }
}
