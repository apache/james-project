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

package org.apache.james.mailbox.store.mail.model.impl;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.io.output.UnsynchronizedByteArrayOutputStream;
import org.apache.james.lifecycle.api.Disposable;
import org.apache.james.mailbox.model.Cid;
import org.apache.james.mailbox.model.ContentType;
import org.apache.james.mailbox.model.ParsedAttachment;
import org.apache.james.mime4j.codec.DecodeMonitor;
import org.apache.james.mime4j.dom.Body;
import org.apache.james.mime4j.dom.Entity;
import org.apache.james.mime4j.dom.Message;
import org.apache.james.mime4j.dom.Multipart;
import org.apache.james.mime4j.dom.SingleBody;
import org.apache.james.mime4j.dom.field.ContentDispositionField;
import org.apache.james.mime4j.dom.field.ContentIdField;
import org.apache.james.mime4j.dom.field.ContentTypeField;
import org.apache.james.mime4j.dom.field.ParsedField;
import org.apache.james.mime4j.message.DefaultMessageWriter;
import org.apache.james.mime4j.stream.Field;
import org.apache.james.mime4j.stream.MimeConfig;
import org.apache.james.mime4j.util.MimeUtil;
import org.apache.james.util.mime.SelectiveTextBodyParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.io.ByteSource;

public class MessageParserImpl implements MessageParser {
    private static final Pattern CONTROL_CHARACTERS = Pattern.compile("[\\x00-\\x1F\\x7F]");

    private static final String CONTENT_TYPE = "Content-Type";
    private static final String CONTENT_ID = "Content-ID";
    private static final String CONTENT_DISPOSITION = "Content-Disposition";
    private static final ContentType DEFAULT_CONTENT_TYPE = ContentType.of("application/octet-stream");
    private static final List<String> ATTACHMENT_CONTENT_DISPOSITIONS = ImmutableList.of(
            ContentDispositionField.DISPOSITION_TYPE_ATTACHMENT.toLowerCase(Locale.US),
            ContentDispositionField.DISPOSITION_TYPE_INLINE.toLowerCase(Locale.US));
    private static final ImmutableList<String> ATTACHMENT_CONTENT_TYPES = ImmutableList.of(
        "application/pgp-signature");
    // The types JMAP Email/get can show as the body (EmailBodyPart)
    private static final ImmutableList<String> BODY_TEXT_CONTENT_TYPES = ImmutableList.of(
        "text/plain", "text/html", "message/disposition-notification");
    private static final Logger LOGGER = LoggerFactory.getLogger(MessageParserImpl.class);

    /**
     * Each attachment is stored, then indexed, on its own: past that number, the parts of a message are only read from
     * the message itself.
     */
    public static final int MAX_ATTACHMENTS = Optional.ofNullable(System.getProperty("james.mailbox.message.max.attachments"))
        .map(Integer::parseInt)
        .orElse(256);

    private final Cid.CidParser cidParser;
    private final int maxAttachments;

    public MessageParserImpl() {
        this(MAX_ATTACHMENTS);
    }

    public MessageParserImpl(int maxAttachments) {
        Preconditions.checkArgument(maxAttachments >= 0, "The maximum number of attachments should not be negative, got %s", maxAttachments);
        this.maxAttachments = maxAttachments;
        cidParser = Cid.parser()
            .relaxed()
            .unwrap();
    }

    public ParsingResult retrieveAttachments(InputStream fullContent) throws IOException {
        Disposable.LeakAware.track();
        FileBufferedBodyFactory bodyFactory = new FileBufferedBodyFactory();
        // Text parts that cannot be attachments (the body of the mail) are not decoded
        SelectiveTextBodyParser parser = new SelectiveTextBodyParser(MimeConfig.PERMISSIVE, DecodeMonitor.SILENT, bodyFactory,
            this::mayBeAttachment);
        try {
            Message message = parser.parseMessage(fullContent);
            return new ParsingResult(retrieveAttachments(message), bodyFactory::dispose);
        } catch (Exception e) {
            // Release associated temporary files
            bodyFactory.dispose();
            throw e;
        }
    }

    public List<ParsedAttachment> retrieveAttachments(Message message) throws IOException {
        Body body = message.getBody();
        if (body instanceof Multipart) {
            Multipart multipartBody = (Multipart) body;
            ImmutableList<ParsedAttachment> attachments = listAttachments(multipartBody, Context.fromSubType(multipartBody.getSubType()))
                .limit(maxAttachments)
                .collect(ImmutableList.toImmutableList());
            if (attachments.size() == maxAttachments) {
                LOGGER.info("Message with {} attachments or more, the next ones are not extracted", maxAttachments);
            }
            return attachments;
        } else {
            if (maxAttachments > 0 && isAttachment(message, Context.BODY)) {
                return ImmutableList.of(retrieveAttachment(message));
            }
            return ImmutableList.of();
        }
    }

    private Stream<ParsedAttachment> listAttachments(Multipart multipart, Context context) {
        return multipart.getBodyParts()
            .stream()
            .flatMap(entity -> listAttachments(entity, context));
    }

    private Stream<ParsedAttachment> listAttachments(Entity entity, Context context) {
        if (isMultipart(entity)) {
            return listAttachments((Multipart) entity.getBody(), Context.fromEntity(entity));
        }
        if (isAttachment(entity, context)) {
            try {
                return Stream.of(retrieveAttachment(entity));
            } catch (IllegalStateException e) {
                LOGGER.warn("The attachment is not well-formed", e);
            } catch (IOException e) {
                LOGGER.warn("There is an error when retrieving attachment", e);
            }
        }
        return Stream.empty();
    }

    private ParsedAttachment retrieveAttachment(Entity entity) throws IOException {
        Optional<ContentTypeField> contentTypeField = getContentTypeField(entity);
        Optional<ContentDispositionField> contentDispositionField = getContentDispositionField(entity);
        Optional<ContentType> contentType = contentTypeField.map(ContentTypeField::getBody)
            .filter(Predicate.not(Strings::isNullOrEmpty))
            .map(ContentType::of);
        Optional<String> name = name(contentTypeField, contentDispositionField);
        Optional<Cid> cid = cid(readHeader(entity, CONTENT_ID, ContentIdField.class));
        boolean isInline = isInline(readHeader(entity, CONTENT_DISPOSITION, ContentDispositionField.class)) && cid.isPresent();

        return ParsedAttachment.builder()
                .contentType(contentType.orElse(DEFAULT_CONTENT_TYPE))
                .content(new ByteSource() {
                    @Override
                    public InputStream openStream() throws IOException {
                        Body body = entity.getBody();
                        if (body instanceof SingleBody) {
                            // Avoid copies for BinaryBody / TextBody
                            SingleBody singleBody = (SingleBody) body;
                            return singleBody.getInputStream();
                        }
                        // Fallback to a memory copy
                        return getContent(body);
                    }
                })
                .name(name)
                .cid(cid)
                .inline(isInline);
    }

    private <T extends ParsedField> Optional<T> readHeader(Entity entity, String headerName, Class<T> clazz) {
        return castField(entity.getHeader().getField(headerName), clazz);
    }

    private Optional<ContentTypeField> getContentTypeField(Entity entity) {
        return castField(entity.getHeader().getField(CONTENT_TYPE), ContentTypeField.class);
    }

    private Optional<ContentDispositionField> getContentDispositionField(Entity entity) {
        return castField(entity.getHeader().getField(CONTENT_DISPOSITION), ContentDispositionField.class);
    }

    @SuppressWarnings("unchecked")
    private <U extends ParsedField> Optional<U> castField(Field field, Class<U> clazz) {
        if (field == null || !clazz.isInstance(field)) {
            return Optional.empty();
        }
        return Optional.of((U) field);
    }

    private Optional<String> name(Optional<ContentTypeField> contentTypeField, Optional<ContentDispositionField> contentDispositionField) {
        return contentTypeField
            .flatMap(field -> Optional.ofNullable(field.getParameter("name")))
            .or(() -> contentDispositionField.map(ContentDispositionField::getFilename))
            .map(MimeUtil::unscrambleHeaderValue)
            // Decoded encoded words can hold any character: control characters (NUL, CR, LF...) are not safe to store
            // (PostgreSQL JSONB rejects NUL) nor to display
            .map(name -> CONTROL_CHARACTERS.matcher(name).replaceAll(" "));
    }

    private Optional<Cid> cid(Optional<ContentIdField> contentIdField) {
        return contentIdField.map(ContentIdField::getId)
            .flatMap(cidParser::parse);
    }

    private boolean isMultipart(Entity entity) {
        return entity.isMultipart() && entity.getBody() instanceof Multipart;
    }

    private boolean isInline(Optional<ContentDispositionField> contentDispositionField) {
        return contentDispositionField.map(ContentDispositionField::isInline)
            .orElse(false);
    }

    /**
     * Whether {@link #retrieveAttachments(Message)} may keep this text part, or a message embedded in it, as an
     * attachment: the others are parsed with an empty body.
     */
    private boolean mayBeAttachment(SelectiveTextBodyParser.TextPart textPart) {
        if (textPart.inEmbeddedMessage()) {
            // An embedded message attachment is written back whole
            return true;
        }
        // Same contexts as retrieveAttachments(Message): a single part message and the parts of an alternative are the body
        if (textPart.isRoot() || textPart.parentIs(Context.MULTIPART_ALTERNATIVE)) {
            return isAttachment(textPart.part(), Context.BODY);
        }
        return isAttachment(textPart.part(), Context.OTHER);
    }

    private boolean isAttachment(Entity part, Context context) {
        if (context == Context.BODY && isTextPart(part)) {
            return isBodyTextPartAnAttachment(part);
        }
        return attachmentDispositionCriterion(part) || attachmentContentTypeCriterion(part) || hadCID(part);
    }

    /**
     * A text part that is the message itself or a part of an alternative is the body, unless it carries what makes it
     * a file: an attachment disposition, a Content-ID, or a name. Keep in step with the JMAP Email/get attachments
     * (EmailBodyPart).
     */
    private boolean isBodyTextPartAnAttachment(Entity part) {
        Optional<String> dispositionType = getContentDispositionField(part)
            .map(ContentDispositionField::getDispositionType);
        boolean attachmentDisposition = dispositionType.filter(ContentDispositionField.DISPOSITION_TYPE_ATTACHMENT::equalsIgnoreCase).isPresent();
        boolean namedInline = dispositionType.filter(ContentDispositionField.DISPOSITION_TYPE_INLINE::equalsIgnoreCase).isPresent() && isNamed(part);
        return attachmentDisposition || namedInline || hadCID(part);
    }

    private boolean isNamed(Entity part) {
        Optional<ContentTypeField> contentTypeField = getContentTypeField(part);
        // mime4j does not decode the RFC 2231 forms of the Content-Type name (name*, name*0*...)
        boolean rfc2231Name = contentTypeField
            .map(field -> field.getParameters().keySet().stream().anyMatch(key -> key.startsWith("name*")))
            .orElse(false);
        return rfc2231Name || name(contentTypeField, getContentDispositionField(part)).isPresent();
    }

    private boolean isTextPart(Entity part) {
        return getContentTypeField(part)
            .map(ContentTypeField::getMimeType)
            .map(mimeType -> mimeType.toLowerCase(Locale.US))
            .map(BODY_TEXT_CONTENT_TYPES::contains)
            .orElse(false);
    }

    private boolean attachmentContentTypeCriterion(Entity part) {
        return getContentTypeField(part)
            .map(ContentTypeField::getMimeType)
            .map(dispositionType -> dispositionType.toLowerCase(Locale.US))
            .map(ATTACHMENT_CONTENT_TYPES::contains)
            .orElse(false);
    }

    private boolean attachmentDispositionCriterion(Entity part) {
        return getContentDispositionField(part)
            .map(ContentDispositionField::getDispositionType)
            .map(dispositionType -> dispositionType.toLowerCase(Locale.US))
            .map(ATTACHMENT_CONTENT_DISPOSITIONS::contains)
            .orElse(false);
    }

    private boolean hadCID(Entity part) {
        return readHeader(part, CONTENT_ID, ContentIdField.class).isPresent();
    }

    private InputStream getContent(Body body) throws IOException {
        DefaultMessageWriter messageWriter = new DefaultMessageWriter();
        UnsynchronizedByteArrayOutputStream out = new UnsynchronizedByteArrayOutputStream();
        messageWriter.writeBody(body, out);
        return out.toInputStream();
    }

    private enum Context {
        BODY,
        OTHER;

        private static final String ALTERNATIVE_SUB_TYPE = "alternative";
        private static final String MULTIPART_ALTERNATIVE = "multipart/" + ALTERNATIVE_SUB_TYPE;

        public static Context fromEntity(Entity entity) {
            if (isMultipartAlternative(entity)) {
                return BODY;
            }
            return OTHER;
        }

        public static Context fromSubType(String subPart) {
            if (isAlternative(subPart)) {
                return BODY;
            }
            return OTHER;
        }

        private static boolean isMultipartAlternative(Entity entity) {
            return entity.getMimeType().equalsIgnoreCase(MULTIPART_ALTERNATIVE);
        }

        private static boolean isAlternative(String subPart) {
            return subPart.equalsIgnoreCase(ALTERNATIVE_SUB_TYPE);
        }

    }
}
