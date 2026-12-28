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

package org.apache.james.transport.mailets;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import jakarta.mail.BodyPart;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.internet.ParseException;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.output.UnsynchronizedByteArrayOutputStream;
import org.apache.james.javax.MultipartUtil;
import org.apache.james.mime4j.codec.DecodeMonitor;
import org.apache.james.mime4j.codec.DecoderUtil;
import org.apache.james.transport.matchers.utils.MimeWalk;
import org.apache.james.transport.matchers.utils.PartFileNames;
import org.apache.mailet.Attribute;
import org.apache.mailet.AttributeName;
import org.apache.mailet.AttributeUtils;
import org.apache.mailet.AttributeValue;
import org.apache.mailet.Mail;
import org.apache.mailet.MailetException;
import org.apache.mailet.base.GenericMailet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.fge.lambdas.Throwing;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

/**
 * <p>
 * Remove attachments from a Message. Supports simple removal, storing to file,
 * or storing to mail attributes.
 * </p>
 * <p>
 * Configuration:
 * </p>
 * <p>
 * 
 * <pre>
 *   &lt;mailet match=&quot;All&quot; class=&quot;StripAttachment&quot; &gt;
 *     &lt;pattern &gt;.*\.xls &lt;/pattern&gt;  &lt;!-- The regular expression that must be matched -- &gt;
 *     &lt;!-- notpattern &gt;.*\.xls &lt;/notpattern--&gt;  &lt;!-- The regular expression that must be matched -- &gt;
 *     &lt;mimeType&gt;text/calendar&lt;/mimeType&gt;  &lt;!-- The matching mimeType -- &gt;
 *     &lt;directory &gt;c:\temp\james_attach &lt;/directory&gt;   &lt;!-- The directory to save to -- &gt;
 *     &lt;remove &gt;all &lt;/remove&gt;   &lt;!-- either &quot;no&quot;, &quot;matched&quot;, &quot;all&quot; -- &gt;
 *     &lt;!-- attribute&gt;my.attribute.name&lt;/attribute --&gt;
 *   &lt;/mailet &gt;
 *   
 *   At least one of pattern, notpattern and mimeType is required.
 * </pre>
 *
 * A part matches the patterns when any of its file names does: the one of its Content-Disposition or the one of its
 * Content-Type.
 *
 * The body of a message that is not a multipart can be removed too: it is then emptied. With "all", it is when it has an
 * attachment disposition or is neither plain text nor HTML (this includes S/MIME messages and bare invitations). With
 * "matched", it is when it matches; a plain text or HTML body needs a file name or an attachment disposition for that.
 * "matched" also removes the matching attachments of the attached messages.
 *
 * When attachments have to be removed, processing the mail fails if a matching one can not be saved.
 *
 * Multiparts nested deeper than 32 levels are not analysed: processing the mail fails if attachments have to be removed.
 * 
 * </p>
 */
public class StripAttachment extends GenericMailet {
    private static final Logger LOGGER = LoggerFactory.getLogger(StripAttachment.class);
    @SuppressWarnings("unchecked")
    private static final Class<Map<String, AttributeValue<byte[]>>> MAP_STRING_BYTES_CLASS = (Class<Map<String, AttributeValue<byte[]>>>) (Object) Map.class;

    @SuppressWarnings("unchecked")
    private static final Class<List<AttributeValue<String>>> LIST_OF_STRINGS = (Class<List<AttributeValue<String>>>)(Object) List.class;
    private static final String MULTIPART_MIME_TYPE = "multipart/*";
    private static final String ATTACHED_MESSAGE_MIME_TYPE = "message/rfc822";
    public static final String PATTERN_PARAMETER_NAME = "pattern";
    public static final String NOTPATTERN_PARAMETER_NAME = "notpattern";
    public static final String MIMETYPE_PARAMETER_NAME = "mimeType";
    public static final String ATTRIBUTE_PARAMETER_NAME = "attribute";
    public static final String DIRECTORY_PARAMETER_NAME = "directory";
    // Either "no", "matched", "all"
    public static final String REMOVE_ATTACHMENT_PARAMETER_NAME = "remove"; 
    // Either "true", "false"
    public static final String DECODE_FILENAME_PARAMETER_NAME = "decodeFilename";
    public static final String REPLACE_FILENAME_PATTERN_PARAMETER_NAME = "replaceFilenamePattern";
    public static final String REMOVE_NONE = "no";
    public static final String REMOVE_ALL = "all";
    public static final String REMOVE_MATCHED = "matched";
    public static final AttributeName REMOVED_ATTACHMENTS = AttributeName.of("org.apache.james.mailet.standard.mailets.StripAttachment.removed");
    public static final AttributeName SAVED_ATTACHMENTS = AttributeName.of("org.apache.james.mailet.standard.mailets.StripAttachment.saved");

    public static final boolean DECODE_FILENAME_DEFAULT_VALUE = false;
    private static final int MAX_MIME_DEPTH = 32;
    private static final boolean IN_ATTACHED_MESSAGE = true;

    @VisibleForTesting String removeAttachments;
    private String directoryName;
    private Optional<AttributeName> attributeName;
    private Optional<Pattern> regExPattern;
    private Optional<Pattern> notRegExPattern;
    private String mimeType;
    private boolean decodeFilename;

    private List<ReplacingPattern> filenameReplacingPatterns;

    /**
     * Checks if the mandatory parameters are present, creates the directory to
     * save the files in (if not present).
     * 
     * @throws MailetException
     */
    @Override
    public void init() throws MailetException {
        regExPattern = regExFromParameter(PATTERN_PARAMETER_NAME);
        notRegExPattern = regExFromParameter(NOTPATTERN_PARAMETER_NAME);
        mimeType = getInitParameter(MIMETYPE_PARAMETER_NAME);
        if (regExPattern.isEmpty() && notRegExPattern.isEmpty() && Strings.isNullOrEmpty(mimeType)) {
            throw new MailetException("At least one of '" + PATTERN_PARAMETER_NAME + "', '" + NOTPATTERN_PARAMETER_NAME + "' or '" + MIMETYPE_PARAMETER_NAME + 
                    "' parameter should be provided.");
        }

        directoryName = getInitParameter(DIRECTORY_PARAMETER_NAME);
        attributeName = getInitParameterAsOptional(ATTRIBUTE_PARAMETER_NAME).map(AttributeName::of);

        removeAttachments = getInitParameter(REMOVE_ATTACHMENT_PARAMETER_NAME, REMOVE_NONE).toLowerCase(Locale.US);
        if (!removeAttachments.equals(REMOVE_MATCHED) && !removeAttachments.equals(REMOVE_ALL) && !removeAttachments.equals(REMOVE_NONE)) {
            throw new MailetException(String.format("Unknown remove parameter value '%s' waiting for '%s', '%s' or '%s'.", 
                    removeAttachments, REMOVE_MATCHED, REMOVE_ALL, REMOVE_NONE));
        }

        if (directoryName != null) {
            createDirectory();
        }

        decodeFilename = getBooleanParameter(getInitParameter(DECODE_FILENAME_PARAMETER_NAME), DECODE_FILENAME_DEFAULT_VALUE);
        String replaceFilenamePattern = getInitParameter(REPLACE_FILENAME_PATTERN_PARAMETER_NAME);
        if (replaceFilenamePattern != null) {
            filenameReplacingPatterns = new PatternExtractor().getPatternsFromString(replaceFilenamePattern);
        } else {
            filenameReplacingPatterns = ImmutableList.of();
        }

        logConfiguration();
    }

    private Optional<Pattern> regExFromParameter(String patternParameterName) throws MailetException {
        String patternString = getInitParameter(patternParameterName);
        try {
            return Optional.ofNullable(patternString)
                .map(Pattern::compile);
        } catch (Exception e) {
            throw new MailetException("Could not compile regex [" + patternString + "].");
        }
    }

    private void createDirectory() throws MailetException {
        try {
            FileUtils.forceMkdir(new File(directoryName));
        } catch (Exception e) {
            throw new MailetException("Could not create directory [" + directoryName + "].", e);
        }
    }

    private void logConfiguration() {
        if (LOGGER.isDebugEnabled()) {
            StringBuilder logMessage = new StringBuilder();
            logMessage.append("StripAttachment is initialised with regex pattern [");
            regExPattern.ifPresent(pattern -> logMessage.append(pattern.pattern()));
            logMessage.append(" / ");
            notRegExPattern.ifPresent(pattern -> logMessage.append(pattern.pattern()));
            logMessage.append(']');

            if (directoryName != null) {
                logMessage.append(" and will save to directory [");
                logMessage.append(directoryName);
                logMessage.append(']');
            }
            attributeName.ifPresent(attributeName -> {
                logMessage.append(" and will store attachments to attribute [");
                logMessage.append(attributeName.asString());
                logMessage.append(']');
            });
            LOGGER.debug(logMessage.toString());
        }
    }
    
    /**
     * Service the mail: scan it for attachments matching the pattern.
     * If a filename matches the pattern: 
     * - the file is stored (using its name) in the given directory (if directoryName is given in the mailet configuration)
     *    and the filename is stored in 'saved' mail list attribute
     * - the part is removed (when removeAttachments mailet configuration property is 'all' or 'matched') 
     *    and the filename is stored in 'removed' mail list attribute
     * - the part filename and its content is stored in mail map attribute (if attributeName is given in the mailet configuration)
     * 
     * @param mail
     *            The mail to service
     * @throws MailetException
     *             Thrown when an error situation is encountered.
     */
    @Override
    public void service(Mail mail) throws MailetException {
        MimeMessage message = getMessageFromMail(mail);
        if (isMultipart(message)) {
            processMultipartPartMessage(message, mail);
        } else if (!removeAttachments.equals(REMOVE_NONE)) {
            withPartContents(mail, contents -> processSinglePartMessage(message, mail, contents, 0));
        }
    }

    private boolean isMultipart(Part part) throws MailetException {
        try {
            return part.isMimeType(MULTIPART_MIME_TYPE);
        } catch (MessagingException e) {
            throw new MailetException("Could not retrieve contenttype of MimePart.", e);
        }
    }

    private MimeMessage getMessageFromMail(Mail mail) throws MailetException {
        try {
            return mail.getMessage();
        } catch (MessagingException e) {
            throw new MailetException("Could not retrieve message from Mail object", e);
        }
    }

    @Override
    public String getMailetInfo() {
        return "StripAttachment";
    }

    /**
     * Checks every part in this part (if it is a Multipart) for having a
     * filename that matches the pattern. 
     * If the name matches: 
     * - the file is stored (using its name) in the given directory (if directoryName is given in the mailet configuration)
     *    and the filename is stored in 'saved' mail list attribute
     * - the part is removed (when removeAttachments mailet configuration property is 'all' or 'matched') 
     *    and the filename is stored in 'removed' mail list attribute
     * - the part filename and its content is stored in mail map attribute (if attributeName is given in the mailet configuration)
     * 
     * Note: this method is recursive, down to MAX_MIME_DEPTH levels.
     * 
     * @param part
     *            The part to analyse.
     * @param mail
     * @return True if one of the subpart was removed
     * @throws Exception
     */
    @VisibleForTesting boolean processMultipartPartMessage(Part part, Mail mail) throws MailetException {
        if (!isMultipart(part)) {
            return false;
        }
        return withPartContents(mail, contents -> processMultipartPartMessage(part, mail, contents, 0, !IN_ATTACHED_MESSAGE));
    }

    @FunctionalInterface
    private interface PartProcessing {
        boolean process(PartContents contents) throws MailetException;
    }

    private boolean withPartContents(Mail mail, PartProcessing processing) throws MailetException {
        PartContents contents = new PartContents(attributeName.flatMap(name ->
            AttributeUtils.getValueAndCastFromMail(mail, name, MAP_STRING_BYTES_CLASS)));
        try {
            return processing.process(contents);
        } finally {
            attributeName.ifPresent(name -> contents.storeIn(mail, name));
        }
    }

    /**
     * Only called when attachments have to be removed.
     *
     * @return True if the message was changed
     */
    private boolean processSinglePartMessage(MimeMessage message, Mail mail, PartContents contents, int depth) throws MailetException {
        try {
            if (mayBeRemoved(message) && shouldBeRemoved(message, mail, contents)) {
                emptyBody(message);
                return true;
            }
            if (removedFromAttachedMessage(message, mail, contents, depth)) {
                saveChanges(message);
                return true;
            }
            return false;
        } catch (MailetException e) {
            throw e;
        } catch (Exception e) {
            // Passing the mail on would keep attachments we were asked to remove
            throw new MailetException("Could not analyse the mail in order to remove its attachments", e);
        }
    }

    /**
     * The text of the message is not an attachment, nor is it to be matched by the random name given to unnamed parts.
     */
    private boolean mayBeRemoved(MimeMessage message) throws MessagingException {
        if (PartFileNames.hasAttachmentDisposition(message)) {
            return true;
        }
        boolean hasFileName = !PartFileNames.declaredBy(message).isEmpty();
        if (isText(message)) {
            return hasFileName && removeAttachments.equals(REMOVE_MATCHED);
        }
        return hasFileName || removeAttachments.equals(REMOVE_ALL) || message.isMimeType(mimeType);
    }

    private boolean isText(MimeMessage message) throws MessagingException {
        String[] contentType = message.getHeader("Content-Type");
        if (contentType == null) {
            return true;
        }
        try {
            ContentType parsed = new ContentType(contentType[0]);
            return parsed.match("text/plain") || parsed.match("text/html");
        } catch (ParseException e) {
            // RFC 2045 section 5.2: read as text/plain
            return true;
        }
    }

    /**
     * An attached message that does not match itself can hold parts that do.
     *
     * @return True if the attached message was changed
     */
    private boolean removedFromAttachedMessage(Part part, Mail mail, PartContents contents, int depth) throws Exception {
        if (!removeAttachments.equals(REMOVE_MATCHED)
            || !part.isMimeType(ATTACHED_MESSAGE_MIME_TYPE)
            || !(part.getContent() instanceof MimeMessage attachedMessage)
            || MimeWalk.isHeaderOnly(attachedMessage)) {
            return false;
        }
        if (depth > MAX_MIME_DEPTH) {
            throw new MailetException("Messages nested deeper than " + MAX_MIME_DEPTH + " levels, could not remove the attachments of the mail");
        }
        boolean changed = isMultipart(attachedMessage)
            ? processMultipartPartMessage(attachedMessage, mail, contents, depth + 1, IN_ATTACHED_MESSAGE)
            : processSinglePartMessage(attachedMessage, mail, contents, depth + 1);
        if (changed) {
            part.setContent(attachedMessage, ATTACHED_MESSAGE_MIME_TYPE);
        }
        return changed;
    }

    private void emptyBody(Message message) throws MessagingException {
        // Describes the removed content
        message.removeHeader("Content-Disposition");
        message.setText("");
        saveChanges(message);
    }

    private void saveChanges(Message message) throws MessagingException {
        String[] messageId = message.getHeader("Message-ID");
        message.saveChanges();
        if (messageId != null) {
            // Jakarta Mail generates a new one for the attached messages
            message.setHeader("Message-ID", messageId[0]);
        }
    }

    private boolean processMultipartPartMessage(Part part, Mail mail, PartContents contents, int depth, boolean inAttachedMessage) throws MailetException {
        if (!isMultipart(part)) {
            return false;
        }
        if (depth > MAX_MIME_DEPTH) {
            // Checked before parsing the content: each level parses the remaining subtree
            if (removeAttachments.equals(REMOVE_NONE)) {
                LOGGER.warn("Multiparts of {} nested deeper than {} levels are not analysed for attachments (StripAttachment mailet)", mail.getName(), MAX_MIME_DEPTH);
                return false;
            }
            throw new MailetException("Multiparts nested deeper than " + MAX_MIME_DEPTH + " levels, could not remove the attachments of the mail");
        }

        try {
            if (inAttachedMessage && MimeWalk.isMultipartWithoutBoundary(part)) {
                return false;
            }
            Multipart multipart = (Multipart) part.getContent();
            boolean atLeastOneRemoved = false;
            boolean subpartHasBeenChanged = false;
            List<BodyPart> bodyParts = MultipartUtil.retrieveBodyParts(multipart);
            for (BodyPart bodyPart: bodyParts) {
                if (isMultipart(bodyPart)) {
                    if (processMultipartPartMessage(bodyPart, mail, contents, depth + 1, inAttachedMessage)) {
                        subpartHasBeenChanged = true;
                    }
                    // Also covers multiparts parsed without any part (truncated input): Jakarta Mail can not write
                    // them back once an ancestor is rewritten
                    if (isEmptyMultipart(bodyPart) || (inAttachedMessage && MimeWalk.isMultipartWithoutBoundary(bodyPart))) {
                        multipart.removeBodyPart(bodyPart);
                    }
                } else {
                    if (shouldBeRemoved(bodyPart, mail, contents)) {
                        multipart.removeBodyPart(bodyPart);
                        atLeastOneRemoved = true;
                    } else if (removedFromAttachedMessage(bodyPart, mail, contents, depth)) {
                        subpartHasBeenChanged = true;
                    }
                }
            }
            if (atLeastOneRemoved || subpartHasBeenChanged) {
                if (multipart.getCount() == 0 && part instanceof Message) {
                    // RFC 2046 forbids empty multiparts: the parent removes empty nested ones, the message body becomes empty text
                    emptyBody((Message) part);
                } else {
                    updateBodyPart(part, multipart);
                }
            }
            return atLeastOneRemoved || subpartHasBeenChanged;
        } catch (Exception e) {
            if (removeAttachments.equals(REMOVE_NONE)) {
                if (e instanceof ParseException) {
                    // A malformed MIME structure comes from the sender, not from the server
                    LOGGER.warn("Failing while parsing {} for attachments (StripAttachment mailet): {}", mail.getName(), e.getMessage());
                } else {
                    LOGGER.error("Failing while analysing part for attachments (StripAttachment mailet).", e);
                }
                return false;
            }
            // Passing the mail on would keep attachments we were asked to remove
            throw new MailetException("Could not analyse the mail in order to remove its attachments", e);
        }
    }

    private boolean isEmptyMultipart(Part part) {
        try {
            return ((Multipart) part.getContent()).getCount() == 0;
        } catch (Exception e) {
            // A part that can not be parsed was already reported by processMultipartPartMessage: its siblings still need processing
            return false;
        }
    }

    private void updateBodyPart(Part part, Multipart newPartContent) throws MessagingException, IOException {
        part.setContent(newPartContent);
        if (part instanceof Message) {
            ensureBoundaries(part);
            saveChanges((Message) part);
        }
    }

    /**
     * A multipart parsed without boundary parameter (accepted leniently by Jakarta Mail) is written back with a
     * "null" boundary, shared by all such nested multiparts, which corrupts the structure. Give them a fresh one.
     */
    private void ensureBoundaries(Part part) throws MessagingException, IOException {
        // Do not decode leaf parts: getContent() throws on a text part in a charset Java does not know (unknown-8bit...)
        if (!hasMultipartContent(part) || !(part.getContent() instanceof MimeMultipart multipart)) {
            return;
        }
        List<BodyPart> bodyParts = MultipartUtil.retrieveBodyParts(multipart);
        for (BodyPart bodyPart : bodyParts) {
            ensureBoundaries(bodyPart);
        }
        ContentType contentType = new ContentType(multipart.getContentType());
        if (contentType.getParameter("boundary") == null) {
            MimeMultipart withBoundary = new MimeMultipart(contentType.getSubType());
            for (BodyPart bodyPart : bodyParts) {
                withBoundary.addBodyPart(bodyPart);
            }
            part.setContent(withBoundary);
        }
    }

    private boolean hasMultipartContent(Part part) throws MessagingException {
        // Rely on the DataHandler: setContent drops the Content-Type header of the part until changes are saved
        String contentType = part.getDataHandler().getContentType();
        if (contentType == null) {
            return false;
        }
        try {
            return new ContentType(contentType).match(MULTIPART_MIME_TYPE);
        } catch (ParseException e) {
            return false;
        }
    }

    private boolean shouldBeRemoved(Part part, Mail mail, PartContents contents) throws Exception {
        List<String> fileNames = getFilenames(part);
        Optional<String> matchingName = fileNames.stream()
            .filter(name -> fileNameMatches(decodeEncodedWords(name)))
            .findFirst();
        String fileName = matchingName.orElse(fileNames.get(0));

        boolean shouldRemove = removeAttachments.equals(REMOVE_ALL);
        if (matchingName.isPresent() || part.isMimeType(mimeType)) {
            String decodedName = decodeEncodedWords(fileName);
            storeBodyPartAsFile(part, mail, decodedName);
            storeBodyPartAsMailAttribute(part, mail, decodedName, contents);
            if (removeAttachments.equals(REMOVE_MATCHED)) {
                shouldRemove = true;
            }
        }
        storeFileNameAsAttribute(mail, AttributeValue.of(fileName), shouldRemove);
        return shouldRemove;
    }

    private String decodeEncodedWords(String fileName) {
        return DecoderUtil.decodeEncodedWords(fileName, DecodeMonitor.SILENT);
    }

    private void storeBodyPartAsFile(Part bodyPart, Mail mail, String fileName) throws Exception {
        if (directoryName != null) {
            Optional<String> savedFileName = saveAttachmentToFile(bodyPart, Optional.of(fileName));
            if (savedFileName.isEmpty() && !removeAttachments.equals(REMOVE_NONE)) {
                throw new MailetException("Could not save an attachment to remove");
            }
            savedFileName.ifPresent(filename -> addFilenameToAttribute(mail, AttributeValue.of(filename), SAVED_ATTACHMENTS));
        }
    }

    private void addFilenameToAttribute(Mail mail, AttributeValue<String> attributeValue, AttributeName attributeName) {
        Function<List<AttributeValue<String>>, List<AttributeValue<?>>> typeWeakner = values ->
                values.stream().map(value -> (AttributeValue<?>) value).collect(Collectors.toList());

        ImmutableList.Builder<AttributeValue<?>> attributeValues = ImmutableList.<AttributeValue<?>>builder()
                .addAll(AttributeUtils
                    .getValueAndCastFromMail(mail, attributeName, LIST_OF_STRINGS)
                    .map(typeWeakner)
                    .orElse(new ArrayList<>()));
        attributeValues.add(attributeValue);
        mail.setAttribute(new Attribute(attributeName, AttributeValue.of(attributeValues.build())));
    }

    private void storeBodyPartAsMailAttribute(Part bodyPart, Mail mail, String fileName, PartContents contents) throws IOException, MessagingException {
        if (attributeName.isPresent()) {
            String key = contents.add(fileName, writeAsBytes(bodyPart));
            if (!key.equals(fileName)) {
                LOGGER.info("Duplicated file name {} for {}, stored as {}", fileName, mail.getName(), key);
            }
        }
    }

    /**
     * The contents of the matched parts of a mail, set once as the attribute rather than copied for each part.
     */
    private static class PartContents {
        private final Map<String, AttributeValue<?>> contents = new LinkedHashMap<>();
        // Next counter to try for a duplicated file name
        private final Map<String, Integer> counters = new HashMap<>();
        private boolean changed = false;

        PartContents(Optional<Map<String, AttributeValue<byte[]>>> previous) {
            previous.ifPresent(contents::putAll);
        }

        String add(String fileName, byte[] content) {
            String key = uniqueKey(contents, fileName, counters);
            contents.put(key, AttributeValue.of(content));
            changed = true;
            return key;
        }

        void storeIn(Mail mail, AttributeName attributeName) {
            if (changed) {
                mail.setAttribute(new Attribute(attributeName, AttributeValue.of(ImmutableMap.copyOf(contents))));
            }
        }
    }

    /**
     * Several parts can have the same name (eg "invite.ics"): derive a unique key ("invite-1.ics", "invite-2.ics"...)
     * rather than dropping the content of the next ones.
     */
    @VisibleForTesting
    static String uniqueKey(Map<String, ?> existing, String fileName) {
        return uniqueKey(existing, fileName, new HashMap<>());
    }

    private static String uniqueKey(Map<String, ?> existing, String fileName, Map<String, Integer> counters) {
        if (!existing.containsKey(fileName)) {
            return fileName;
        }
        int extensionIndex = fileName.lastIndexOf('.');
        String baseName = extensionIndex > 0 ? fileName.substring(0, extensionIndex) : fileName;
        String extension = extensionIndex > 0 ? fileName.substring(extensionIndex) : "";
        for (int counter = counters.getOrDefault(fileName, 1); ; counter++) {
            String candidate = baseName + "-" + counter + extension;
            if (!existing.containsKey(candidate)) {
                counters.put(fileName, counter + 1);
                return candidate;
            }
        }
    }

    private static byte[] writeAsBytes(Part bodyPart) throws IOException, MessagingException {
        UnsynchronizedByteArrayOutputStream byteArrayOutputStream = new UnsynchronizedByteArrayOutputStream();
        bodyPart.writeTo(byteArrayOutputStream);
        return byteArrayOutputStream.toByteArray();
    }

    private void storeFileNameAsAttribute(Mail mail, AttributeValue<String> fileName, boolean hasToBeStored) {
        if (hasToBeStored) {
            addFilenameToAttribute(mail, fileName, REMOVED_ATTACHMENTS);
        }
    }

    @VisibleForTesting String getFilename(Part part) {
        return getFilenames(part).get(0);
    }

    /**
     * @return the file names of the part: a random one when it has none
     */
    private List<String> getFilenames(Part part) {
        try {
            List<String> fileNames = PartFileNames.declaredBy(part)
                .stream()
                .map(name -> renameWithConfigurationPattern(decodeFilename(name)))
                .toList();
            if (!fileNames.isEmpty()) {
                return fileNames;
            }
        } catch (Exception e) {
            LOGGER.warn("Unparsable filename, using a random filename instead.", e);
        }
        return ImmutableList.of(randomFilename());
    }

    private String randomFilename() {
        return UUID.randomUUID().toString();
    }

    private String renameWithConfigurationPattern(String fileName) {
        if (filenameReplacingPatterns != null) {
            boolean debug = false;
            return new ContentReplacer(debug).applyPatterns(filenameReplacingPatterns, fileName);
        }
        return fileName;
    }

    private String decodeFilename(String fileName) {
        if (decodeFilename) {
            try {
                return MimeUtility.decodeText(fileName);
            } catch (UnsupportedEncodingException e) {
                LOGGER.info("File name in an unsupported charset, using it as is: {}", e.getMessage());
            }
        }
        return fileName;
    }

    /**
     * Checks if the given name matches the pattern.
     * 
     * @param name
     *            The name to check for a match.
     * @return True if a match is found, false otherwise.
     */
    @VisibleForTesting boolean fileNameMatches(String name) {
        if (patternsAreEquals()) {
            return false;
        }
        boolean result = isMatchingPattern(name, regExPattern).orElse(false)
                || !isMatchingPattern(name, notRegExPattern).orElse(true);

        LOGGER.debug("attachment {} {}", name, result ? "matches" : "does not match");
        return result;
    }

    private boolean patternsAreEquals() {
        return regExPattern.map(Pattern::pattern).equals(notRegExPattern.map(Pattern::pattern));
    }

    private Optional<Boolean> isMatchingPattern(String name, Optional<Pattern> pattern) {
        return pattern.map(p -> p.matcher(name).matches());
    }

    /**
     * Saves the content of the part to a file in the given directory, using the
     * name of the part. Created files have unique names.
     * 
     * @param part
     *            The MIME part to save.
     * @return
     * @throws Exception
     */
    @VisibleForTesting Optional<String> saveAttachmentToFile(Part part, Optional<String> fileName) throws Exception {
        // Opened first: fails for an unknown transfer encoding
        try (InputStream inputStream = part.getInputStream()) {
            File outputFile = outputFile(part, fileName);

            LOGGER.debug("saving content of {}...", outputFile.getName());
            try (OutputStream outputStream = new FileOutputStream(outputFile)) {
                IOUtils.copy(inputStream, outputStream);
            } catch (Exception e) {
                FileUtils.deleteQuietly(outputFile);
                throw e;
            }

            return Optional.of(outputFile.getName());
        } catch (Exception e) {
            LOGGER.error("Error while saving contents of", e);
            return Optional.empty();
        }
    }

    private File outputFile(Part part, Optional<String> fileName) throws MessagingException, IOException {
        Optional<String> maybePartFileName = fileName.or(Throwing.supplier(() -> Optional.ofNullable(part.getFileName())).sneakyThrow());
        return createTempFile(fileName.orElse(maybePartFileName.orElse(null)));
    }

    private File createTempFile(String originalFileName) throws IOException {
        OutputFileName outputFileName = OutputFileName.from(originalFileName);
        return Files.createTempFile(new File(directoryName).toPath(), outputFileName.getPrefix(), outputFileName.getSuffix()).toFile();
    }

    @VisibleForTesting static class OutputFileName {

        private static final char PAD_CHAR = '_';
        private static final int MIN_LENGTH = 3;
        private static final String DEFAULT_SUFFIX = ".bin";

        public static OutputFileName from(String originalFileName) {
            if (!originalFileName.contains(".")) {
                return new OutputFileName(prependedPrefix(originalFileName), DEFAULT_SUFFIX);
            }

            int lastDotPosition = originalFileName.lastIndexOf(".");
            return new OutputFileName(prependedPrefix(originalFileName.substring(0, lastDotPosition)), 
                    originalFileName.substring(lastDotPosition));
        }

        @VisibleForTesting static String prependedPrefix(String prefix) {
            return Strings.padStart(prefix, MIN_LENGTH, PAD_CHAR);
        }

        private final String prefix;
        private final String suffix;

        private OutputFileName(String prefix, String suffix) {
            this.prefix = prefix;
            this.suffix = suffix;
        }

        public String getPrefix() {
            return prefix;
        }

        public String getSuffix() {
            return suffix;
        }
    }
}

