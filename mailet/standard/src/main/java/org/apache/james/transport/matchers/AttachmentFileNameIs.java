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
 
package org.apache.james.transport.matchers;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import jakarta.mail.MessagingException;
import jakarta.mail.Part;

import org.apache.james.core.MailAddress;
import org.apache.james.mime4j.codec.DecodeMonitor;
import org.apache.james.mime4j.codec.DecoderUtil;
import org.apache.james.mime4j.util.MimeUtil;
import org.apache.james.transport.matchers.utils.MimeWalk;
import org.apache.james.transport.matchers.utils.PartFileNames;
import org.apache.mailet.Mail;
import org.apache.mailet.base.GenericMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

/**
 * <P>Checks if at least one attachment has a file name which matches any
 * element of a comma-separated or space-separated list of file name masks.</P>
 * <P>Syntax: <CODE>match="AttachmentFileNameIs=[-d] [-z] <I>masks</I>"</CODE></P>
 * <P>The match is case insensitive.</P>
 * <P>File name masks may start with a wildcard '*'.</P>
 * <P>Multiple file name masks can be specified, e.g.: '*.scr,*.bat'.</P>
 * <P>If '<CODE>-d</CODE>' is coded, some debug info will be logged.</P>
 * <P>If '<CODE>-z</CODE>' is coded, the check will be non-recursively applied
 * to the contents of any attached '*.zip' file.</P>
 *
 * @version CVS $Revision$ $Date$
 * @since 2.2.0
 */
public class AttachmentFileNameIs extends GenericMatcher {
    private static final Logger LOGGER = LoggerFactory.getLogger(AttachmentFileNameIs.class);

    /**
     * Transforms <I>fileName<I> in a trimmed lowercase string usable for matching agains the masks.
     * Also decode encoded words.
     */
    public static String cleanFileName(String fileName) {
        return DecoderUtil.decodeEncodedWords(fileName.toLowerCase(Locale.US).trim(), DecodeMonitor.SILENT);
    }
    
    /** Match string for zip files. */
    protected static final String ZIP_SUFFIX = ".zip";

    private static final long MAX_INFLATED_BYTES = 10 * 1024 * 1024;
    private static final boolean MATCH_WHEN_TOO_LARGE = true;
    
    /**
     * represents a single parsed file name mask.
     */
    
    /**
     * Controls certain log messages.
     */
    @VisibleForTesting
    MimeWalk.Configuration configuration = MimeWalk.Configuration.DEFAULT;
    

    @Override
    public void init() throws MessagingException {
        configuration = MimeWalk.Configuration.parse(getCondition());
    }

    /** 
     * Either every recipient is matching or neither of them.
     * @throws MessagingException if no matching attachment is found and at least one exception was thrown
     */
    @Override
    public Collection<MailAddress> match(Mail mail) throws MessagingException {
        return new MimeWalk(configuration, this::partMatch, MimeWalk.DESCEND_INTO_ATTACHED_MESSAGES)
            .matchMail(mail);
    }

    private boolean partMatch(Part part) throws MessagingException, IOException {
        List<String> fileNames = PartFileNames.declaredBy(part)
            .stream()
            .map(MimeUtil::unscrambleHeaderValue)
            .map(AttachmentFileNameIs::cleanFileName)
            .distinct()
            .toList();

        for (String fileName : fileNames) {
            if (matchFound(fileName)) {
                if (configuration.isDebug()) {
                    LOGGER.debug("matched {}", fileName);
                }
                return true;
            }
        }
        return configuration.unzipIsRequested() && isZip(part, fileNames) && matchFoundInZip(part);
    }

    private boolean isZip(Part part, List<String> fileNames) throws MessagingException {
        return fileNames.stream().anyMatch(fileName -> fileName.endsWith(ZIP_SUFFIX))
            || part.isMimeType("application/zip")
            || part.isMimeType("application/x-zip")
            || part.isMimeType("application/x-zip-compressed");
    }

    /**
     * Checks if <I>fileName</I> matches with at least one of the <CODE>masks</CODE>.
     * 
     * @param fileName
     */
    protected boolean matchFound(String fileName) {
        for (MimeWalk.Mask mask1 : configuration.masks()) {
            if (mask1.match(fileName)) {
                return true; // matching file found
            }
        }
        return false;
    }

    /**
     * Checks if <I>part</I> is a zip containing a file that matches with at least one of the <CODE>masks</CODE>.
     *
     *@param part
     */
    protected boolean matchFoundInZip(Part part) throws MessagingException, IOException {
        Path file = Files.createTempFile("AttachmentFileNameIs", ZIP_SUFFIX);
        try {
            try (InputStream content = part.getInputStream()) {
                Files.copy(content, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return matchFoundInZip(file);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private boolean matchFoundInZip(Path file) throws IOException {
        // Reads the names from the central directory, as unzip tools do: no entry is inflated
        try (ZipFile zipFile = new ZipFile(file.toFile())) {
            if (zipFile.stream().anyMatch(this::matchFound)) {
                return true;
            }
        } catch (ZipException e) {
            LOGGER.debug("Zip without a readable central directory, looking for its entries", e);
            return matchFoundInZipEntries(file, MATCH_WHEN_TOO_LARGE);
        }
        try {
            // The central directory only lists the last archive of concatenated ones
            return matchFoundInZipEntries(file, !MATCH_WHEN_TOO_LARGE);
        } catch (ZipException e) {
            LOGGER.debug("Entries that can not be read in sequence, relying on the central directory", e);
            return false;
        }
    }

    /**
     * Best effort: an entry has to be inflated to find the next one, which is only done up to MAX_INFLATED_BYTES.
     *
     * @param matchWhenTooLarge the result beyond that limit, the other names being unknown
     */
    private boolean matchFoundInZipEntries(Path file, boolean matchWhenTooLarge) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(file))) {
            byte[] buffer = new byte[8192];
            long inflated = 0;
            ZipEntry zipEntry;
            while ((zipEntry = zis.getNextEntry()) != null) {
                if (matchFound(zipEntry)) {
                    return true;
                }
                int read;
                while ((read = zis.read(buffer)) >= 0) {
                    inflated += read;
                    if (inflated > MAX_INFLATED_BYTES) {
                        LOGGER.debug("Zip inflating to more than {} bytes, its next entries are not read", MAX_INFLATED_BYTES);
                        return matchWhenTooLarge;
                    }
                }
            }
            return false;
        }
    }

    private boolean matchFound(ZipEntry zipEntry) {
        String fileName = cleanFileName(zipEntry.getName());
        boolean matching = matchFound(fileName);
        if (matching && configuration.isDebug()) {
            LOGGER.debug("matched zip entry {}", fileName);
        }
        return matching;
    }
}
