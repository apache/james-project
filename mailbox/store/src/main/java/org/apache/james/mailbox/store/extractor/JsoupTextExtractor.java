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

package org.apache.james.mailbox.store.extractor;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.apache.commons.io.IOUtils;
import org.apache.james.mailbox.extractor.ParsedContent;
import org.apache.james.mailbox.extractor.TextExtractor;
import org.apache.james.mailbox.model.ContentType;
import org.apache.james.mailbox.model.ContentType.MimeType;
import org.jsoup.internal.StringUtil;
import org.jsoup.nodes.CDataNode;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.parser.Parser;
import org.jsoup.parser.StreamParser;
import org.jsoup.parser.Tag;
import org.jsoup.select.NodeVisitor;

import com.google.common.annotations.VisibleForTesting;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

public class JsoupTextExtractor implements TextExtractor {
    private static final String TITLE_HTML_TAG = "title";
    private static final String NO_BASE_URI = "";
    private static final MimeType TEXT_HTML = MimeType.of("text/html");
    private static final MimeType TEXT_PLAIN = MimeType.of("text/plain");
    // The formatting elements of the HTML parsing algorithm: the only ones a parser recreates by itself
    private static final Set<String> FORMATTING_TAGS = Set.of("a", "b", "big", "code", "em", "font", "i", "nobr",
        "s", "small", "strike", "strong", "tt", "u");

    @Override
    public boolean applicable(ContentType contentType) {
        if (contentType == null) {
            return false;
        }
        return contentType.mimeType().equals(TEXT_HTML) || contentType.mimeType().equals(TEXT_PLAIN);
    }

    @Override
    public ParsedContent extractContent(InputStream inputStream, ContentType contentType) throws Exception {
        if (inputStream == null || contentType == null) {
            return ParsedContent.empty();
        }
        Charset charset = contentType.charset().orElse(StandardCharsets.UTF_8);
        if (contentType.mimeType().equals(TEXT_HTML)) {
            return parseHtmlContent(inputStream, charset);
        }
        if (contentType.mimeType().equals(TEXT_PLAIN)) {
            return parsePlainTextContent(inputStream, charset);
        }
        return ParsedContent.empty();
    }

    @Override
    public Mono<ParsedContent> extractContentReactive(InputStream inputStream, ContentType contentType) {
        if (inputStream == null || contentType == null) {
            return Mono.just(ParsedContent.empty());
        }
        Charset charset = contentType.charset().orElse(StandardCharsets.UTF_8);
        if (contentType.mimeType().equals(TEXT_HTML)) {
            return Mono.fromCallable(() -> parseHtmlContent(inputStream, charset))
                .subscribeOn(Schedulers.boundedElastic());
        }
        if (contentType.mimeType().equals(TEXT_PLAIN)) {
            return Mono.fromCallable(() -> parsePlainTextContent(inputStream, charset))
                .subscribeOn(Schedulers.boundedElastic());
        }
        return Mono.just(ParsedContent.empty());
    }

    private ParsedContent parsePlainTextContent(InputStream inputStream, Charset charset) throws IOException {
        return ParsedContent.of(IOUtils.toString(inputStream, charset));
    }

    private ParsedContent parseHtmlContent(InputStream inputStream, Charset charset) throws IOException {
        Document doc = parseHtml(new InputStreamReader(inputStream, charset));
        doc.select(TITLE_HTML_TAG).remove();
        return ParsedContent.of(text(doc));
    }

    /**
     * Parses the HTML while unwrapping the formatting elements as soon as they are closed.
     *
     * <p>The HTML parsing algorithm recreates the formatting elements still active each time text follows a
     * closed paragraph, with all their attributes. A small input repeating such paragraphs hence builds a DOM
     * thousands of times larger than itself. Formatting elements are inline: unwrapping them leaves the text
     * unchanged, and keeps the DOM proportional to the input.</p>
     */
    @VisibleForTesting
    static Document parseHtml(Reader reader) {
        StreamParser streamParser = new StreamParser(Parser.htmlParser()).parse(reader, NO_BASE_URI);
        streamParser.stream()
            .filter(element -> FORMATTING_TAGS.contains(element.normalName()))
            .forEach(Element::unwrap);
        return streamParser.document();
    }

    /**
     * Same output as {@link Element#text()}, in a single traversal.
     *
     * <p>{@link Element#text()} checks, for each text boundary element (object, button, select...), whether its whole
     * subtree holds text before adding a separator. Nested boundary elements hence make it quadratic. Here the
     * separator is added lazily, when the first non-blank text of the boundary element is met.</p>
     */
    static String text(Element root) {
        StringBuilder accum = new StringBuilder();
        new TextAccumulator(accum).traverse(root);
        return accum.toString().trim();
    }

    private static class TextAccumulator implements NodeVisitor {
        private static final int PRESERVE_WHITESPACE_LOOKUP_DEPTH = 6;

        private final StringBuilder accum;
        private Element pendingBoundary;

        TextAccumulator(StringBuilder accum) {
            this.accum = accum;
        }

        @Override
        public void head(Node node, int depth) {
            if (node instanceof TextNode textNode) {
                if (pendingBoundary != null && !textNode.isBlank()) {
                    appendSeparator();
                    pendingBoundary = null;
                }
                appendNormalisedText(textNode);
            } else if (node instanceof Element element && accum.length() > 0) {
                if (element.isBlock() || element.nameIs("br")) {
                    appendSeparator();
                } else if (pendingBoundary == null && element.tag().is(Tag.TextBoundary) && element.childNodeSize() > 0
                    && !lastCharIsWhitespace()) {
                    pendingBoundary = element;
                }
            }
        }

        @Override
        public void tail(Node node, int depth) {
            if (node instanceof Element element) {
                if (element == pendingBoundary) {
                    pendingBoundary = null;
                }
                Node next = node.nextSibling();
                if (needsTrailingTextSeparator(element)
                    && (next instanceof TextNode || next instanceof Element nextElement && nextElement.tag().isInline())) {
                    appendSeparator();
                }
            }
        }

        private void appendSeparator() {
            if (!lastCharIsWhitespace()) {
                accum.append(' ');
            }
        }

        private boolean lastCharIsWhitespace() {
            return accum.length() != 0 && accum.charAt(accum.length() - 1) == ' ';
        }

        private void appendNormalisedText(TextNode textNode) {
            String text = textNode.getWholeText();
            if (preserveWhitespace(textNode.parent()) || textNode instanceof CDataNode) {
                accum.append(text);
            } else {
                StringUtil.appendNormalisedWhitespace(accum, text, lastCharIsWhitespace());
            }
        }

        private static boolean preserveWhitespace(Node node) {
            if (node instanceof Element element) {
                Element current = element;
                for (int i = 0; i < PRESERVE_WHITESPACE_LOOKUP_DEPTH && current != null; i++) {
                    if (current.tag().preserveWhitespace()) {
                        return true;
                    }
                    current = current.parent();
                }
            }
            return false;
        }

        private static boolean needsTrailingTextSeparator(Element element) {
            return element.tag().is(Tag.TextBoundary)
                || !element.tag().isInline()
                || element.children().stream().anyMatch(Element::isBlock);
        }
    }
}
