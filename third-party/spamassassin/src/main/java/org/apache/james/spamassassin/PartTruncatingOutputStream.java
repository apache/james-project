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

package org.apache.james.spamassassin;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Shortens the large parts of a message while keeping all of its parts, so that a large attachment does not hide what follows it.
 *
 * What exceeds the limit is dropped up to the next blank line, or the next line starting with '--' (thus any MIME delimiter): a base64
 * attachment contains neither. The message is not parsed, so that a malformed one can't be used to hide content.
 */
class PartTruncatingOutputStream extends FilterOutputStream {
    private static final byte[] CRLF = {'\r', '\n'};

    private final long limit;
    private long partSize = 0;
    private boolean lineStart = true;
    private boolean lineIsEmpty = true;
    private boolean lineIsDash = false;
    private boolean lastLineComplete = true;

    PartTruncatingOutputStream(OutputStream out, long limit) {
        super(out);
        this.limit = limit;
    }

    @Override
    public void write(int b) throws IOException {
        boolean delimiter = lineIsDash && b == '-';
        boolean blankLine = lineIsEmpty && b == '\n';

        if (delimiter || blankLine) {
            if (partSize >= limit) {
                resume(delimiter ? '-' : '\r');
            }
            partSize = 0;
        }
        if (partSize < limit) {
            out.write(b);
            partSize++;
            lastLineComplete = b == '\n';
        }

        lineIsEmpty = b == '\n' || (lineStart && b == '\r');
        lineIsDash = lineStart && b == '-';
        lineStart = b == '\n';
    }

    private void resume(char droppedLineStart) throws IOException {
        if (!lastLineComplete) {
            out.write(CRLF);
        }
        out.write(droppedLineStart);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
        for (int i = offset; i < offset + length; i++) {
            write(bytes[i]);
        }
    }
}
