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

package org.apache.james.util.mime;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Optional;

import org.apache.james.mime4j.MimeException;
import org.apache.james.mime4j.MimeIOException;
import org.apache.james.mime4j.codec.DecodeMonitor;
import org.apache.james.mime4j.dom.Entity;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.field.LenientFieldParser;
import org.apache.james.mime4j.internal.ParserStreamContentHandler;
import org.apache.james.mime4j.message.BodyFactory;
import org.apache.james.mime4j.message.BodyPart;
import org.apache.james.mime4j.message.DefaultBodyDescriptorBuilder;
import org.apache.james.mime4j.message.HeaderImpl;
import org.apache.james.mime4j.message.MessageImpl;
import org.apache.james.mime4j.parser.ContentHandler;
import org.apache.james.mime4j.parser.MimeStreamParser;
import org.apache.james.mime4j.stream.BodyDescriptor;
import org.apache.james.mime4j.stream.Field;
import org.apache.james.mime4j.stream.MimeConfig;

/**
 * Parses a message into a mime4j DOM, as {@link org.apache.james.mime4j.message.DefaultMessageBuilder} does (permissive
 * field parsing, content decoding, embedded messages parsed), but without reading the text bodies the caller will never
 * look at.
 *
 * <p>mime4j hands every <code>text/*</code> body to {@link BodyFactory#textBody(InputStream, String)}, which only sees
 * the charset: a factory cannot tell a text attachment from the body of the mail, and decodes (base64,
 * quoted-printable) and buffers them all. Here the {@link TextPartSelector} sees the <code>Content-*</code> header fields
 * of the part and its enclosing container, and the parts it rejects get an empty text body: their content is skipped by
 * the parser, which only scans for the next boundary.</p>
 */
public class SelectiveTextBodyParser {

    /**
     * The text part about to be read, as known when its body starts.
     *
     * @param part a view of the part: its <code>Content-*</code> header fields only, no body, no parent
     * @param parentMimeType the media type of the enclosing multipart, or <code>message/rfc822</code> for the root entity
     *                       of an embedded message. Empty for the root entity of the parsed message.
     * @param inEmbeddedMessage whether the part belongs to a message embedded in the parsed one
     */
    public record TextPart(Entity part, Optional<String> parentMimeType, boolean inEmbeddedMessage) {
        public boolean isRoot() {
            return parentMimeType.isEmpty();
        }

        public boolean parentIs(String mimeType) {
            return parentMimeType.map(parent -> parent.equalsIgnoreCase(mimeType)).orElse(false);
        }
    }

    @FunctionalInterface
    public interface TextPartSelector {
        /**
         * @return false when the content of this text part will never be read: it then gets an empty body
         */
        boolean shouldRead(TextPart textPart);
    }

    private static final String MESSAGE_RFC822 = "message/rfc822";
    private static final String CONTENT_FIELD_PREFIX = "content-";
    private static final InputStream EMPTY = InputStream.nullInputStream();

    private final MimeConfig config;
    private final DecodeMonitor monitor;
    private final BodyFactory bodyFactory;
    private final TextPartSelector selector;

    public SelectiveTextBodyParser(MimeConfig config, DecodeMonitor monitor, BodyFactory bodyFactory, TextPartSelector selector) {
        this.config = config;
        this.monitor = monitor;
        this.bodyFactory = bodyFactory;
        this.selector = selector;
    }

    public Message parseMessage(InputStream inputStream) throws IOException {
        try {
            MessageImpl message = new MessageImpl();
            DefaultBodyDescriptorBuilder bodyDescriptorBuilder = new DefaultBodyDescriptorBuilder(null, LenientFieldParser.getParser(), monitor);
            MimeStreamParser parser = new MimeStreamParser(config, monitor, bodyDescriptorBuilder);
            parser.setContentHandler(new SelectingContentHandler(new ParserStreamContentHandler(message, bodyFactory), selector));
            parser.setContentDecoding(true);
            parser.setRecurse();
            parser.parse(inputStream);
            return message;
        } catch (MimeException e) {
            throw new MimeIOException(e);
        }
    }

    private static class SelectingContentHandler implements ContentHandler {
        private final ContentHandler delegate;
        private final TextPartSelector selector;
        // Media types of the enclosing multiparts and embedded messages, innermost first
        private final Deque<String> containers = new ArrayDeque<>();
        private int messageDepth = 0;
        private int embeddedMessages = 0;
        private HeaderImpl currentHeader;

        SelectingContentHandler(ContentHandler delegate, TextPartSelector selector) {
            this.delegate = delegate;
            this.selector = selector;
        }

        @Override
        public void startMessage() throws MimeException {
            if (messageDepth > 0) {
                containers.push(MESSAGE_RFC822);
                embeddedMessages++;
            }
            messageDepth++;
            delegate.startMessage();
        }

        @Override
        public void endMessage() throws MimeException {
            messageDepth--;
            if (messageDepth > 0) {
                containers.pop();
                embeddedMessages--;
            }
            delegate.endMessage();
        }

        @Override
        public void startBodyPart() throws MimeException {
            delegate.startBodyPart();
        }

        @Override
        public void endBodyPart() throws MimeException {
            delegate.endBodyPart();
        }

        @Override
        public void startHeader() throws MimeException {
            currentHeader = new HeaderImpl();
            delegate.startHeader();
        }

        @Override
        public void field(Field field) throws MimeException {
            // The fields reaching the handler are already parsed by the body descriptor builder: keeping the
            // Content-* ones costs no parsing
            if (field.getName().toLowerCase(Locale.US).startsWith(CONTENT_FIELD_PREFIX)) {
                currentHeader.addField(field);
            }
            delegate.field(field);
        }

        @Override
        public void endHeader() throws MimeException {
            delegate.endHeader();
        }

        @Override
        public void preamble(InputStream is) throws MimeException, IOException {
            delegate.preamble(is);
        }

        @Override
        public void epilogue(InputStream is) throws MimeException, IOException {
            delegate.epilogue(is);
        }

        @Override
        public void startMultipart(BodyDescriptor bd) throws MimeException {
            containers.push(bd.getMimeType());
            delegate.startMultipart(bd);
        }

        @Override
        public void endMultipart() throws MimeException {
            containers.pop();
            delegate.endMultipart();
        }

        @Override
        public void body(BodyDescriptor bd, InputStream is) throws MimeException, IOException {
            if (bd.getMimeType().startsWith("text/") && !selector.shouldRead(currentTextPart())) {
                delegate.body(bd, EMPTY);
                return;
            }
            delegate.body(bd, is);
        }

        private TextPart currentTextPart() {
            BodyPart view = new BodyPart();
            view.setHeader(currentHeader);
            return new TextPart(view, Optional.ofNullable(containers.peek()), embeddedMessages > 0);
        }

        @Override
        public void raw(InputStream is) throws MimeException, IOException {
            delegate.raw(is);
        }
    }
}
