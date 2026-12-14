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

package org.apache.james.rspamd.model;

import java.io.IOException;
import java.util.Comparator;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.james.util.streams.Iterators;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;

public class AnalysisResultDeserializer extends StdDeserializer<AnalysisResult> {
    public static final String SPAMD_RESULT_HEADER = "X-Spamd-Result";

    public AnalysisResultDeserializer() {
        this(null);
    }

    protected AnalysisResultDeserializer(Class<?> vc) {
        super(vc);
    }

    @Override
    public AnalysisResult deserialize(JsonParser jp, DeserializationContext deserializationContext) throws IOException {
        JsonNode node = jp.getCodec().readTree(jp);
        AnalysisResult.Action action = deserializeAction(node.get("action").asText());
        float score = node.get("score").floatValue();
        float requiredScore = node.get("required_score").floatValue();
        Optional<String> desiredRewriteSubject = deserializeRewriteSubject(node);
        Optional<String> virusNote = deserializeClamVirus(node);
        Optional<String> spamdResult = deserializeSpamdResult(node, action, score, requiredScore);

        return new AnalysisResult(action, score, requiredScore, desiredRewriteSubject, virusNote, spamdResult);
    }

    /**
     * The X-Spamd-Result header Rspamd asks to add through its milter_headers module, else the same header built from
     * the symbols of the reply: `default: False [3.50 / 14.00]; DATE_IN_PAST(1.00)[51163]; ...`
     */
    private Optional<String> deserializeSpamdResult(JsonNode node, AnalysisResult.Action action, float score, float requiredScore) {
        return milterHeader(node, SPAMD_RESULT_HEADER)
            .or(() -> Optional.of(spamdResultFromSymbols(node, action, score, requiredScore)));
    }

    private Optional<String> milterHeader(JsonNode node, String headerName) {
        JsonNode header = node.path("milter").path("add_headers").path(headerName);
        if (header.isArray()) {
            header = header.path(0);
        }
        if (header.isObject()) {
            header = header.path("value");
        }
        return Optional.of(header)
            .filter(JsonNode::isTextual)
            .map(JsonNode::asText)
            .map(AnalysisResultDeserializer::sanitize);
    }

    private String spamdResultFromSymbols(JsonNode node, AnalysisResult.Action action, float score, float requiredScore) {
        Stream<String> verdict = Stream.of(String.format(Locale.US, "default: %s [%.2f / %.2f]",
            action.isSpam() ? "True" : "False", score, requiredScore));
        Stream<String> symbols = Iterators.toStream(node.path("symbols").elements())
            .sorted(Comparator.comparing(symbol -> symbol.path("name").asText()))
            .map(symbol -> String.format(Locale.US, "%s(%.2f)[%s]",
                symbol.path("name").asText(),
                symbol.path("score").floatValue(),
                Iterators.toStream(symbol.path("options").elements())
                    .map(JsonNode::asText)
                    .collect(Collectors.joining(","))));
        return sanitize(Stream.concat(verdict, symbols).collect(Collectors.joining("; ")));
    }

    // Symbol options come from the scanned mail: keep the value on one line of printable ASCII, folded when written.
    // Rspamd may fold its own value: unfold it.
    private static String sanitize(String value) {
        return value.replaceAll("[\\r\\n]+[ \\t]*", " ")
            .replaceAll("\\p{Cntrl}", " ")
            .replaceAll("[^\\x20-\\x7E]", "?");
    }

    private AnalysisResult.Action deserializeAction(String actionAsString) {
        for (AnalysisResult.Action action : AnalysisResult.Action.values()) {
            if (action.getDescription().equals(actionAsString)) {
                return action;
            }
        }
        throw new RuntimeException("There is no match deserialized action.");
    }

    private Optional<String> deserializeRewriteSubject(JsonNode node) {
        return Optional.ofNullable(node.get("subject")).map(JsonNode::asText);
    }

    private Optional<String> deserializeClamVirus(JsonNode node) {
        JsonNode clamVirusJsonNode = node.get("symbols").get("CLAM_VIRUS");
        return Optional.ofNullable(clamVirusJsonNode).map(JsonNode::toString);
    }

}
