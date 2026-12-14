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

import static org.apache.james.backends.opensearch.IndexCreationFactory.RAW;
import static org.apache.james.mailbox.opensearch.DefaultMailboxMappingFactory.STANDARD;
import static org.apache.james.mailbox.opensearch.OpenSearchMailboxConfiguration.DEFAULT_TEXT_FUZZINESS_SEARCH;

import java.text.Normalizer;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import jakarta.inject.Inject;
import jakarta.mail.Flags;

import org.apache.commons.lang3.StringUtils;
import org.apache.james.mailbox.model.SearchQuery;
import org.apache.james.mailbox.opensearch.OpenSearchMailboxConfiguration;
import org.apache.james.mailbox.opensearch.json.JsonMessageConstants;
import org.apache.james.mailbox.store.search.mime.HeaderCollection;
import org.apache.james.mime4j.dom.address.Mailbox;
import org.apache.james.mime4j.field.address.LenientAddressParser;
import org.opensearch.client.json.JsonData;
import org.opensearch.client.opensearch._types.FieldValue;
import org.opensearch.client.opensearch._types.query_dsl.BoolQuery;
import org.opensearch.client.opensearch._types.query_dsl.ChildScoreMode;
import org.opensearch.client.opensearch._types.query_dsl.MatchAllQuery;
import org.opensearch.client.opensearch._types.query_dsl.MatchPhrasePrefixQuery;
import org.opensearch.client.opensearch._types.query_dsl.MatchPhraseQuery;
import org.opensearch.client.opensearch._types.query_dsl.MatchQuery;
import org.opensearch.client.opensearch._types.query_dsl.NestedQuery;
import org.opensearch.client.opensearch._types.query_dsl.Operator;
import org.opensearch.client.opensearch._types.query_dsl.Query;
import org.opensearch.client.opensearch._types.query_dsl.RangeQuery;
import org.opensearch.client.opensearch._types.query_dsl.SimpleQueryStringQuery;
import org.opensearch.client.opensearch._types.query_dsl.TermQuery;
import org.opensearch.client.opensearch._types.query_dsl.TermsQuery;
import org.opensearch.client.opensearch._types.query_dsl.TermsQueryField;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;

public class DefaultCriterionConverter implements CriterionConverter {
    private static final CharMatcher QUERY_STRING_CONTROL_CHAR = CharMatcher.anyOf("\"~|*");

    public static boolean matchesQueryStringHeuristic(String query) {
        if (QUERY_STRING_CONTROL_CHAR.matchesAnyOf(query)) {
            return true;
        }
        return Splitter.on(' ').splitToStream(query)
            .anyMatch(s -> s.startsWith("-"));
    }

    protected final Map<Class<?>, Function<SearchQuery.Criterion, Query>> criterionConverterMap;
    protected final Map<Class<?>, BiFunction<String, SearchQuery.HeaderOperator, Query>> headerOperatorConverterMap;
    protected final String textFuzzinessSearchValue;
    protected final boolean useQueryStringQuery;
    protected final boolean accentFolding;

    @Inject
    public DefaultCriterionConverter(OpenSearchMailboxConfiguration openSearchMailboxConfiguration) {
        this.criterionConverterMap = new HashMap<>();
        this.headerOperatorConverterMap = new HashMap<>();
        this.textFuzzinessSearchValue = evaluateFuzzinessValue(openSearchMailboxConfiguration.textFuzzinessSearchEnable());
        this.useQueryStringQuery = openSearchMailboxConfiguration.isUseQueryStringQuery();
        this.accentFolding = openSearchMailboxConfiguration.isAccentFolding();

        registerCriterionConverters();
        registerHeaderOperatorConverters();
    }

    @VisibleForTesting
    public DefaultCriterionConverter() {
        this.criterionConverterMap = new HashMap<>();
        this.headerOperatorConverterMap = new HashMap<>();
        this.textFuzzinessSearchValue = evaluateFuzzinessValue(DEFAULT_TEXT_FUZZINESS_SEARCH);
        this.useQueryStringQuery = false;
        this.accentFolding = false;

        registerCriterionConverters();
        registerHeaderOperatorConverters();
    }

    protected String evaluateFuzzinessValue(boolean textFuzzinessSearchEnable) {
        if (textFuzzinessSearchEnable) {
            return "AUTO";
        }
        return "0";
    }

    protected void registerCriterionConverters() {
        registerCriterionConverter(SearchQuery.FlagCriterion.class, this::convertFlag);
        registerCriterionConverter(SearchQuery.UidCriterion.class, this::convertUid);
        registerCriterionConverter(SearchQuery.MessageIdCriterion.class, this::convertMessageId);
        registerCriterionConverter(SearchQuery.ConjunctionCriterion.class, this::convertConjunction);
        registerCriterionConverter(SearchQuery.HeaderCriterion.class, this::convertHeader);
        registerCriterionConverter(SearchQuery.SubjectCriterion.class, this::convertSubject);
        registerCriterionConverter(SearchQuery.TextCriterion.class, this::convertTextCriterion);
        registerCriterionConverter(SearchQuery.CustomFlagCriterion.class, this::convertCustomFlagCriterion);

        registerCriterionConverter(SearchQuery.AllCriterion.class,
            criterion -> new MatchAllQuery.Builder().build().toQuery());

        registerCriterionConverter(SearchQuery.ModSeqCriterion.class,
            criterion -> createNumericFilter(JsonMessageConstants.MODSEQ, criterion.getOperator()));

        registerCriterionConverter(SearchQuery.SizeCriterion.class,
            criterion -> createNumericFilter(JsonMessageConstants.SIZE, criterion.getOperator()));

        registerCriterionConverter(SearchQuery.InternalDateCriterion.class,
            criterion -> dateRangeFilter(JsonMessageConstants.DATE, criterion.getOperator()));

        registerCriterionConverter(SearchQuery.SaveDateCriterion.class,
            criterion -> dateRangeFilter(JsonMessageConstants.SAVE_DATE, criterion.getOperator()));

        registerCriterionConverter(SearchQuery.AttachmentCriterion.class, this::convertAttachmentCriterion);
        registerCriterionConverter(SearchQuery.MimeMessageIDCriterion.class, this::convertMimeMessageIDCriterion);
        registerCriterionConverter(SearchQuery.ThreadIdCriterion.class, this::convertThreadIdCriterion);
    }

    @SuppressWarnings("unchecked")
    protected <T extends SearchQuery.Criterion> void registerCriterionConverter(Class<T> type, Function<T, Query> f) {
        criterionConverterMap.put(type, (Function<SearchQuery.Criterion, Query>) f);
    }

    protected void registerHeaderOperatorConverters() {
        registerHeaderOperatorConverter(
            SearchQuery.ExistsOperator.class,
            (headerName, operator) -> new NestedQuery.Builder()
                .path(JsonMessageConstants.HEADERS)
                .query(new TermQuery.Builder()
                    .field(JsonMessageConstants.HEADERS + "." + JsonMessageConstants.HEADER.NAME)
                    .value(new FieldValue.Builder().stringValue(headerName).build())
                    .build()
                    .toQuery())
                .scoreMode(ChildScoreMode.Avg)
                .build()
                .toQuery());

        registerHeaderOperatorConverter(
            SearchQuery.AddressOperator.class,
            (headerName, operator) -> manageAddressFields(headerName, nfc(operator.getAddress())));

        registerHeaderOperatorConverter(
            SearchQuery.DateOperator.class,
            (headerName, operator) -> dateRangeFilter(JsonMessageConstants.SENT_DATE, operator));

        registerHeaderOperatorConverter(
            SearchQuery.ContainsOperator.class,
            (headerName, operator) -> new NestedQuery.Builder()
                .path(JsonMessageConstants.HEADERS)
                .query(new BoolQuery.Builder()
                    .must(new TermQuery.Builder()
                        .field(JsonMessageConstants.HEADERS + "." + JsonMessageConstants.HEADER.NAME)
                        .value(new FieldValue.Builder().stringValue(headerName).build())
                        .build()
                        .toQuery())
                    .must(new MatchQuery.Builder()
                        .field(JsonMessageConstants.HEADERS + "." + JsonMessageConstants.HEADER.VALUE)
                        .query(new FieldValue.Builder().stringValue(nfc(operator.getValue())).build())
                        .operator(Operator.And)
                        .build()
                        .toQuery())
                    .build()
                    .toQuery())
                .scoreMode(ChildScoreMode.Avg)
                .build()
                .toQuery());
    }

    @SuppressWarnings("unchecked")
    protected <T extends SearchQuery.HeaderOperator> void registerHeaderOperatorConverter(Class<T> type, BiFunction<String, T, Query> f) {
        headerOperatorConverterMap.put(type, (BiFunction<String, SearchQuery.HeaderOperator, Query>) f);
    }

    /**
     * Searched text is normalized to NFC, like the indexed text, see {@link org.apache.james.mailbox.opensearch.json.MessageToOpenSearchJson}.
     */
    protected static String nfc(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFC);
    }

    @Override
    public Query convertCriterion(SearchQuery.Criterion criterion) {
        Query query = criterionConverterMap.get(criterion.getClass()).apply(criterion);
        if (!accentFolding) {
            return query;
        }
        return withoutAccents(criterion)
            .map(strippedCriterion -> eitherOf(query, criterionConverterMap.get(strippedCriterion.getClass()).apply(strippedCriterion)))
            .orElse(query);
    }

    /**
     * The index holds the words both as written and with their accents folded, but the search keeps the accents of the
     * searched value: the value is also searched with its accents stripped, so that "mélina" finds "Melina".
     */
    private Optional<SearchQuery.Criterion> withoutAccents(SearchQuery.Criterion criterion) {
        if (criterion instanceof SearchQuery.SubjectCriterion subjectCriterion) {
            return stripAccents(subjectCriterion.getSubject())
                .map(SearchQuery::subject);
        }
        if (criterion instanceof SearchQuery.TextCriterion textCriterion) {
            return stripAccents(textCriterion.getOperator().getValue())
                .map(value -> textCriterion(textCriterion.getType(), value));
        }
        return Optional.empty();
    }

    private SearchQuery.Criterion textCriterion(SearchQuery.Scope scope, String value) {
        return switch (scope) {
            case BODY -> SearchQuery.bodyContains(value);
            case FULL -> SearchQuery.mailContains(value);
            case ATTACHMENTS -> SearchQuery.attachmentContains(value);
            case ATTACHMENT_FILE_NAME -> SearchQuery.attachmentFileName(value);
        };
    }

    private Optional<SearchQuery.HeaderOperator> withoutAccents(SearchQuery.HeaderOperator operator) {
        if (operator instanceof SearchQuery.AddressOperator addressOperator) {
            return stripAccents(addressOperator.getAddress())
                .map(SearchQuery.AddressOperator::new);
        }
        if (operator instanceof SearchQuery.ContainsOperator containsOperator) {
            return stripAccents(containsOperator.getValue())
                .map(SearchQuery.ContainsOperator::new);
        }
        return Optional.empty();
    }

    private static Optional<String> stripAccents(String value) {
        return Optional.of(StringUtils.stripAccents(value))
            .filter(stripped -> !stripped.equals(value));
    }

    private Query eitherOf(Query query, Query strippedQuery) {
        return new BoolQuery.Builder()
            .should(query)
            .should(strippedQuery)
            .minimumShouldMatch("1")
            .build()
            .toQuery();
    }

    protected Query convertAttachmentCriterion(SearchQuery.AttachmentCriterion criterion) {
        return new TermQuery.Builder()
            .field(JsonMessageConstants.HAS_ATTACHMENT)
            .value(new FieldValue.Builder().booleanValue(criterion.getOperator().isSet()).build())
            .build()
            .toQuery();
    }

    protected Query convertMimeMessageIDCriterion(SearchQuery.MimeMessageIDCriterion criterion) {
        return new TermQuery.Builder()
            .field(JsonMessageConstants.MIME_MESSAGE_ID)
            .value(new FieldValue.Builder().stringValue(criterion.getMessageID()).build())
            .build()
            .toQuery();
    }

    protected Query convertThreadIdCriterion(SearchQuery.ThreadIdCriterion criterion) {
        return new TermQuery.Builder()
            .field(JsonMessageConstants.THREAD_ID)
            .value(new FieldValue.Builder().stringValue(criterion.getThreadId().serialize()).build())
            .build()
            .toQuery();
    }

    protected Query convertCustomFlagCriterion(SearchQuery.CustomFlagCriterion criterion) {
        Query termQuery = new TermQuery.Builder()
            .field(JsonMessageConstants.USER_FLAGS)
            .value(new FieldValue.Builder().stringValue(criterion.getFlag()).build())
            .build()
            .toQuery();
        if (criterion.getOperator().isSet()) {
            return termQuery;
        } else {
            return new BoolQuery.Builder()
                .mustNot(termQuery)
                .build()
                .toQuery();
        }
    }

    protected Query convertTextCriterion(SearchQuery.TextCriterion textCriterion) {
        String value = nfc(textCriterion.getOperator().getValue());
        switch (textCriterion.getType()) {
            case BODY:
                if (useQueryStringQuery && matchesQueryStringHeuristic(value)) {
                    return new SimpleQueryStringQuery.Builder()
                        .fields(ImmutableList.of(JsonMessageConstants.TEXT_BODY, JsonMessageConstants.HTML_BODY))
                        .query(value)
                        .defaultOperator(Operator.And)
                        .lenient(true)
                        .build().toQuery();
                } else {
                    return new BoolQuery.Builder()
                        .should(new MatchQuery.Builder()
                            .field(JsonMessageConstants.TEXT_BODY)
                            .query(new FieldValue.Builder().stringValue(value).build())
                            .fuzziness(textFuzzinessSearchValue)
                            .operator(Operator.And)
                            .build()
                            .toQuery())
                        .should(new MatchQuery.Builder()
                            .field(JsonMessageConstants.HTML_BODY)
                            .query(new FieldValue.Builder().stringValue(value).build())
                            .fuzziness(textFuzzinessSearchValue)
                            .operator(Operator.And)
                            .build()
                            .toQuery())
                        .build()
                        .toQuery();
                }
            case FULL:
                if (useQueryStringQuery && matchesQueryStringHeuristic(value)) {
                    return new BoolQuery.Builder()
                        .should(new SimpleQueryStringQuery.Builder()
                            .fields(ImmutableList.of(JsonMessageConstants.TEXT_BODY, JsonMessageConstants.HTML_BODY, JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.TEXT_CONTENT))
                            .query(value)
                            .defaultOperator(Operator.And)
                            .lenient(true)
                            .build().toQuery())
                        .should(new TermQuery.Builder()
                            .field(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.FILE_EXTENSION)
                            .value(new FieldValue.Builder().stringValue(value).build())
                            .build()
                            .toQuery())
                        .should(headersContain(value))
                        .build()
                        .toQuery();
                } else {
                    return new BoolQuery.Builder()
                        .should(new MatchQuery.Builder()
                            .field(JsonMessageConstants.TEXT_BODY)
                            .query(new FieldValue.Builder().stringValue(value).build())
                            .fuzziness(textFuzzinessSearchValue)
                            .operator(Operator.And)
                            .build()
                            .toQuery())
                        .should(new MatchQuery.Builder()
                            .field(JsonMessageConstants.HTML_BODY)
                            .query(new FieldValue.Builder().stringValue(value).build())
                            .fuzziness(textFuzzinessSearchValue)
                            .operator(Operator.And)
                            .build()
                            .toQuery())
                        .should(new MatchQuery.Builder()
                            .field(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.TEXT_CONTENT)
                            .query(new FieldValue.Builder().stringValue(value).build())
                            .fuzziness(textFuzzinessSearchValue)
                            .operator(Operator.And)
                            .build()
                            .toQuery())
                        .should(new TermQuery.Builder()
                            .field(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.FILE_EXTENSION)
                            .value(new FieldValue.Builder().stringValue(value).build())
                            .build()
                            .toQuery())
                        .should(headersContain(value))
                        .build()
                        .toQuery();
                }
            case ATTACHMENTS:
                if (useQueryStringQuery && matchesQueryStringHeuristic(value)) {
                    return new BoolQuery.Builder()
                        .should(new SimpleQueryStringQuery.Builder()
                            .fields(ImmutableList.of(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.TEXT_CONTENT))
                            .query(value)
                            .defaultOperator(Operator.And)
                            .lenient(true)
                            .build().toQuery())
                        .should(new TermQuery.Builder()
                            .field(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.FILE_EXTENSION)
                            .value(new FieldValue.Builder().stringValue(value).build())
                            .build()
                            .toQuery())
                        .build()
                        .toQuery();
                } else {
                    return new BoolQuery.Builder()
                        .should(new MatchQuery.Builder()
                            .field(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.TEXT_CONTENT)
                            .query(new FieldValue.Builder().stringValue(value).build())
                            .fuzziness(textFuzzinessSearchValue)
                            .operator(Operator.And)
                            .build()
                            .toQuery())
                        .should(new TermQuery.Builder()
                            .field(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.FILE_EXTENSION)
                            .value(new FieldValue.Builder().stringValue(value).build())
                            .build()
                            .toQuery())
                        .build()
                        .toQuery();
                }
            case ATTACHMENT_FILE_NAME:
                if (useQueryStringQuery && matchesQueryStringHeuristic(value)) {
                    return new BoolQuery.Builder()
                        .should(new SimpleQueryStringQuery.Builder()
                            .fields(ImmutableList.of(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.FILENAME))
                            .query(value)
                            .defaultOperator(Operator.And)
                            .lenient(true)
                            .build().toQuery())
                        .build()
                        .toQuery();
                } else {
                    return new BoolQuery.Builder()
                        .should(new MatchQuery.Builder()
                            .field(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.FILENAME)
                            .query(new FieldValue.Builder().stringValue(value).build())
                            .fuzziness(textFuzzinessSearchValue)
                            .operator(Operator.And)
                            .build()
                            .toQuery())
                        .should(new TermQuery.Builder()
                            .field(JsonMessageConstants.ATTACHMENTS + "." + JsonMessageConstants.Attachment.FILE_EXTENSION)
                            .value(new FieldValue.Builder().stringValue(value).build())
                            .build()
                            .toQuery())
                        .build()
                        .toQuery();
                }
            default:
                throw new RuntimeException("Unknown SCOPE for text criterion");
        }
    }

    protected Query dateRangeFilter(String field, SearchQuery.DateOperator dateOperator) {
        return new BoolQuery.Builder()
            .filter(convertDateOperator(field,
                dateOperator.getType(),
                DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                    DateResolutionFormatter.computeLowerDate(
                        DateResolutionFormatter.convertDateToZonedDateTime(dateOperator.getDate()),
                        dateOperator.getDateResultion())),
                DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                    DateResolutionFormatter.computeUpperDate(
                        DateResolutionFormatter.convertDateToZonedDateTime(dateOperator.getDate()),
                        dateOperator.getDateResultion()))))
            .build()
            .toQuery();
    }

    protected Query convertConjunction(SearchQuery.ConjunctionCriterion criterion) {
        return convertToBoolQuery(criterion.getCriteria().stream().map(this::convertCriterion),
            convertConjunctionType(criterion.getType()));
    }

    protected BiFunction<BoolQuery.Builder, Query, BoolQuery.Builder> convertConjunctionType(SearchQuery.Conjunction type) {
        switch (type) {
            case AND:
                return BoolQuery.Builder::must;
            case OR:
                return BoolQuery.Builder::should;
            case NOR:
                return BoolQuery.Builder::mustNot;
            default:
                throw new RuntimeException("Unexpected conjunction criteria " + type);
        }
    }

    @SuppressWarnings("ReturnValueIgnored")
    protected Query convertToBoolQuery(Stream<Query> stream, BiFunction<BoolQuery.Builder, Query, BoolQuery.Builder> addCriterionToBoolQuery) {
        BoolQuery.Builder builder = new BoolQuery.Builder();
        stream.forEach(query -> addCriterionToBoolQuery.apply(builder, query));
        return builder.build().toQuery();
    }

    protected Query convertFlag(SearchQuery.FlagCriterion flagCriterion) {
        SearchQuery.BooleanOperator operator = flagCriterion.getOperator();
        Flags.Flag flag = flagCriterion.getFlag();
        if (flag.equals(Flags.Flag.DELETED)) {
            return new BoolQuery.Builder()
                .filter(new TermQuery.Builder()
                    .field(JsonMessageConstants.IS_DELETED)
                    .value(new FieldValue.Builder().booleanValue(operator.isSet()).build())
                    .build()
                    .toQuery())
                .build()
                .toQuery();
        }
        if (flag.equals(Flags.Flag.ANSWERED)) {
            return new BoolQuery.Builder()
                .filter(new TermQuery.Builder()
                    .field(JsonMessageConstants.IS_ANSWERED)
                    .value(new FieldValue.Builder().booleanValue(operator.isSet()).build())
                    .build()
                    .toQuery())
                .build()
                .toQuery();
        }
        if (flag.equals(Flags.Flag.DRAFT)) {
            return new BoolQuery.Builder()
                .filter(new TermQuery.Builder()
                    .field(JsonMessageConstants.IS_DRAFT)
                    .value(new FieldValue.Builder().booleanValue(operator.isSet()).build())
                    .build()
                    .toQuery())
                .build()
                .toQuery();
        }
        if (flag.equals(Flags.Flag.SEEN)) {
            return new BoolQuery.Builder()
                .filter(new TermQuery.Builder()
                    .field(JsonMessageConstants.IS_UNREAD)
                    .value(new FieldValue.Builder().booleanValue(!operator.isSet()).build())
                    .build()
                    .toQuery())
                .build()
                .toQuery();
        }
        if (flag.equals(Flags.Flag.RECENT)) {
            return new BoolQuery.Builder()
                .filter(new TermQuery.Builder()
                    .field(JsonMessageConstants.IS_RECENT)
                    .value(new FieldValue.Builder().booleanValue(operator.isSet()).build())
                    .build()
                    .toQuery())
                .build()
                .toQuery();
        }
        if (flag.equals(Flags.Flag.FLAGGED)) {
            return new BoolQuery.Builder()
                .filter(new TermQuery.Builder()
                    .field(JsonMessageConstants.IS_FLAGGED)
                    .value(new FieldValue.Builder().booleanValue(operator.isSet()).build())
                    .build()
                    .toQuery())
                .build()
                .toQuery();
        }
        throw new RuntimeException("Unknown flag used in Flag search criterion");
    }

    protected Query createNumericFilter(String fieldName, SearchQuery.NumericOperator operator) {
        switch (operator.getType()) {
            case EQUALS:
                return new BoolQuery.Builder()
                    .filter(new RangeQuery.Builder()
                        .field(fieldName)
                        .gte(JsonData.of(operator.getValue()))
                        .lte(JsonData.of(operator.getValue()))
                        .build()
                        .toQuery())
                    .build()
                    .toQuery();
            case GREATER_THAN:
                return new BoolQuery.Builder()
                    .filter(new RangeQuery.Builder()
                        .field(fieldName)
                        .gt(JsonData.of(operator.getValue()))
                        .build()
                        .toQuery())
                    .build()
                    .toQuery();
            case LESS_THAN:
                return new BoolQuery.Builder()
                    .filter(new RangeQuery.Builder()
                        .field(fieldName)
                        .lt(JsonData.of(operator.getValue()))
                        .build()
                        .toQuery())
                    .build()
                    .toQuery();
            default:
                throw new RuntimeException("A non existing numeric operator was triggered");
        }
    }

    protected Query convertUid(SearchQuery.UidCriterion uidCriterion) {
        if (uidCriterion.getOperator().getRange().length == 0) {
            return new BoolQuery.Builder().build().toQuery();
        }
        SearchQuery.UidRange[] ranges = uidCriterion.getOperator().getRange();

        ImmutableList<FieldValue> singleUids = Arrays.stream(ranges)
            .filter(r -> r.getLowValue().equals(r.getHighValue()))
            .map(r -> new FieldValue.Builder().longValue(r.getLowValue().asLong()).build())
            .collect(ImmutableList.toImmutableList());

        Stream<Query> rangeQueries = Arrays.stream(ranges)
            .filter(r -> !r.getLowValue().equals(r.getHighValue()))
            .map(this::uidRangeFilter);

        Stream<Query> termsQuery = singleUids.isEmpty() ? Stream.empty() :
            Stream.of(new TermsQuery.Builder()
                .field(JsonMessageConstants.UID)
                .terms(new TermsQueryField.Builder()
                    .value(singleUids)
                    .build())
                .build()
                .toQuery());

        return new BoolQuery.Builder()
            .filter(convertToBoolQuery(
                Stream.concat(rangeQueries, termsQuery), BoolQuery.Builder::should))
            .build()
            .toQuery();
    }

    protected Query convertMessageId(SearchQuery.MessageIdCriterion messageIdCriterion) {
        return new TermQuery.Builder()
            .field(JsonMessageConstants.MESSAGE_ID)
            .value(new FieldValue.Builder().stringValue(messageIdCriterion.getMessageId().serialize()).build())
            .build()
            .toQuery();
    }

    protected Query uidRangeFilter(SearchQuery.UidRange numericRange) {
        return new RangeQuery.Builder()
            .field(JsonMessageConstants.UID)
            .lte(JsonData.of(numericRange.getHighValue().asLong()))
            .gte(JsonData.of(numericRange.getLowValue().asLong()))
            .build()
            .toQuery();
    }

    /**
     * RFC 9051 section 6.4.4: TEXT matches the header or the body of the message.
     *
     * Indexing every header is optional (opensearch.indexHeaders): the subject, the addresses and the Message-ID,
     * always indexed, are matched on their own fields too.
     */
    protected Query headersContain(String value) {
        return new BoolQuery.Builder()
            .should(new MatchQuery.Builder()
                .field(JsonMessageConstants.SUBJECT)
                .query(new FieldValue.Builder().stringValue(value).build())
                .operator(Operator.And)
                .build()
                .toQuery())
            .should(addressesContain(JsonMessageConstants.FROM, value))
            .should(addressesContain(JsonMessageConstants.TO, value))
            .should(addressesContain(JsonMessageConstants.CC, value))
            .should(addressesContain(JsonMessageConstants.BCC, value))
            .should(mimeMessageIdIs(value))
            .should(new NestedQuery.Builder()
                .path(JsonMessageConstants.HEADERS)
                .query(new MatchQuery.Builder()
                    .field(JsonMessageConstants.HEADERS + "." + JsonMessageConstants.HEADER.VALUE)
                    .query(new FieldValue.Builder().stringValue(value).build())
                    .operator(Operator.And)
                    .build()
                    .toQuery())
                .scoreMode(ChildScoreMode.Avg)
                .build()
                .toQuery())
            .build()
            .toQuery();
    }

    private Query addressesContain(String field, String value) {
        BoolQuery.Builder builder = new BoolQuery.Builder();
        Stream.of(JsonMessageConstants.EMailer.NAME, JsonMessageConstants.EMailer.ADDRESS, JsonMessageConstants.EMailer.DOMAIN)
            .forEach(subField -> builder.should(new MatchQuery.Builder()
                .field(field + "." + subField)
                .query(new FieldValue.Builder().stringValue(value).build())
                .operator(Operator.And)
                .build()
                .toQuery()));
        return builder
            .should(new MatchQuery.Builder()
                .field(field + "." + JsonMessageConstants.EMailer.ADDRESS + "." + RAW)
                .query(new FieldValue.Builder().stringValue(value).build())
                .build()
                .toQuery())
            .build()
            .toQuery();
    }

    private Query mimeMessageIdIs(String value) {
        String trimmed = value.trim();
        String bracketed = trimmed.startsWith("<") ? trimmed : "<" + trimmed + ">";
        return new TermsQuery.Builder()
            .field(JsonMessageConstants.MIME_MESSAGE_ID)
            .terms(new TermsQueryField.Builder()
                .value(Stream.of(trimmed, bracketed)
                    .distinct()
                    .map(term -> new FieldValue.Builder().stringValue(term).build())
                    .collect(ImmutableList.toImmutableList()))
                .build())
            .build()
            .toQuery();
    }

    protected Query convertHeader(SearchQuery.HeaderCriterion headerCriterion) {
        String headerName = headerCriterion.getHeaderName().toLowerCase(Locale.US);
        Query query = convertHeaderOperator(headerName, headerCriterion.getOperator());
        if (!accentFolding) {
            return query;
        }
        return withoutAccents(headerCriterion.getOperator())
            .map(strippedOperator -> eitherOf(query, convertHeaderOperator(headerName, strippedOperator)))
            .orElse(query);
    }

    private Query convertHeaderOperator(String headerName, SearchQuery.HeaderOperator operator) {
        return headerOperatorConverterMap.get(operator.getClass())
            .apply(headerName, operator);
    }

    protected Query convertSubject(SearchQuery.SubjectCriterion headerCriterion) {
        String subject = nfc(headerCriterion.getSubject());
        if (useQueryStringQuery && matchesQueryStringHeuristic(subject)) {
            return new SimpleQueryStringQuery.Builder()
                .fields(ImmutableList.of(JsonMessageConstants.SUBJECT))
                .query(subject)
                .defaultOperator(Operator.And)
                .lenient(true)
                .build().toQuery();
        } else {
            return new MatchQuery.Builder()
                .field(JsonMessageConstants.SUBJECT)
                .query(new FieldValue.Builder()
                    .stringValue(subject)
                    .build())
                .fuzziness(textFuzzinessSearchValue)
                .operator(Operator.And)
                .build()
                .toQuery();
        }
    }

    protected Query manageAddressFields(String headerName, String value) {
        BoolQuery.Builder builder = new BoolQuery.Builder();
        fullMailboxQuery(getFieldNameFromHeaderName(headerName), value).ifPresent(builder::should);
        return builder
            .should(new MatchQuery.Builder()
                .field(getFieldNameFromHeaderName(headerName) + "." + JsonMessageConstants.EMailer.NAME)
                .query(new FieldValue.Builder().stringValue(value).build())
                .operator(Operator.And)
                .build()
                .toQuery())
            .should(addressWordsQuery(getFieldNameFromHeaderName(headerName) + "." + JsonMessageConstants.EMailer.ADDRESS, value))
            .should(new MatchQuery.Builder()
                .field(getFieldNameFromHeaderName(headerName) + "." + JsonMessageConstants.EMailer.DOMAIN)
                .query(new FieldValue.Builder().stringValue(value).build())
                .analyzer(STANDARD)
                .operator(Operator.And)
                .build()
                .toQuery())
            .should(new MatchQuery.Builder()
                .field(getFieldNameFromHeaderName(headerName) + "." + JsonMessageConstants.EMailer.ADDRESS + "." + RAW)
                .query(new FieldValue.Builder().stringValue(value).build())
                .build()
                .toQuery())
            .build()
            .toQuery();
    }

    // A value such as "John Smith <john.smith@domain.tld>" is a whole mailbox: match its name and its exact address.
    private Optional<Query> fullMailboxQuery(String field, String value) {
        Mailbox mailbox = LenientAddressParser.DEFAULT.parseMailbox(value);
        if (mailbox == null || mailbox.getName() == null) {
            return Optional.empty();
        }
        return Optional.of(new BoolQuery.Builder()
            .must(new MatchQuery.Builder()
                .field(field + "." + JsonMessageConstants.EMailer.NAME)
                .query(new FieldValue.Builder().stringValue(mailbox.getName()).build())
                .operator(Operator.And)
                .build()
                .toQuery())
            .must(new MatchQuery.Builder()
                .field(field + "." + JsonMessageConstants.EMailer.ADDRESS + "." + RAW)
                .query(new FieldValue.Builder().stringValue(mailbox.getAddress()).build())
                .build()
                .toQuery())
            .build()
            .toQuery());
    }

    // The words of the value must follow each other in the address. When the value holds a separator, its last word
    // may be the start of a word, so "bob@domain" finds "bob@domain.local". A single word must be whole, so "lina"
    // does not find every "@linacorp.tld" address.
    private Query addressWordsQuery(String field, String value) {
        if (CharMatcher.javaLetterOrDigit().matchesAllOf(value)) {
            return new MatchPhraseQuery.Builder()
                .field(field)
                .query(value)
                .analyzer(STANDARD)
                .build()
                .toQuery();
        }
        return new MatchPhrasePrefixQuery.Builder()
            .field(field)
            .query(value)
            .analyzer(STANDARD)
            .build()
            .toQuery();
    }

    protected String getFieldNameFromHeaderName(String headerName) {
        switch (headerName.toLowerCase(Locale.US)) {
            case HeaderCollection.TO:
                return JsonMessageConstants.TO;
            case HeaderCollection.CC:
                return JsonMessageConstants.CC;
            case HeaderCollection.BCC:
                return JsonMessageConstants.BCC;
            case HeaderCollection.FROM:
                return JsonMessageConstants.FROM;
            default:
                throw new RuntimeException("Header not recognized as Addess Header : " + headerName);
        }
    }

    protected Query convertDateOperator(String field, SearchQuery.DateComparator dateComparator, String lowDateString, String upDateString) {
        switch (dateComparator) {
            case BEFORE:
                return new RangeQuery.Builder()
                    .field(field)
                    .lt(JsonData.of(lowDateString))
                    .build()
                    .toQuery();
            case AFTER:
                return new RangeQuery.Builder()
                    .field(field)
                    .gte(JsonData.of(upDateString))
                    .build()
                    .toQuery();
            case ON:
                return new RangeQuery.Builder()
                    .field(field)
                    .lt(JsonData.of(upDateString))
                    .gte(JsonData.of(lowDateString))
                    .build()
                    .toQuery();
            default:
                throw new RuntimeException("Unknown date operator");
        }
    }
}
