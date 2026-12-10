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

package org.apache.james.blob.aes;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

import com.google.common.base.Preconditions;

/**
 * Fails with an {@link IOException} instead of silently truncating the content when
 * the underlying stream holds more than {@code maxSize} bytes.
 */
class SizeLimitedInputStream extends FilterInputStream {
    private final long maxSize;
    private long count;

    SizeLimitedInputStream(InputStream in, long maxSize) {
        super(in);
        Preconditions.checkArgument(maxSize > 0, "maxSize must be strictly positive");
        this.maxSize = maxSize;
    }

    @Override
    public int read() throws IOException {
        int result = in.read();
        if (result != -1) {
            increment(1);
        }
        return result;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        int result = in.read(b, off, len);
        if (result > 0) {
            increment(result);
        }
        return result;
    }

    @Override
    public long skip(long n) throws IOException {
        long result = in.skip(n);
        if (result > 0) {
            increment(result);
        }
        return result;
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    @Override
    public synchronized void mark(int readlimit) {
        // mark is not supported
    }

    @Override
    public synchronized void reset() throws IOException {
        throw new IOException("mark/reset not supported");
    }

    private void increment(long read) throws IOException {
        count += read;
        if (count > maxSize) {
            throw new IOException("Blob exceeds the maximum blob size of " + maxSize + " bytes");
        }
    }
}
