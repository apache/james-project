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

package org.apache.james.imapserver.netty;

import java.util.ArrayDeque;
import java.util.zip.Deflater;

import com.google.common.annotations.VisibleForTesting;

import io.netty.util.concurrent.FastThreadLocal;

/**
 * Raw DEFLATE compressors (about 256 KiB of native memory each) shared by the IMAP COMPRESS connections of each event
 * loop thread: a connection leases one while it writes a response and gives it back, reset, once the response is
 * written. Compression memory then follows the responses being written rather than the compressed connections.
 *
 * A thread keeps at most maxIdlePerThread idle compressors: the others are ended when given back.
 *
 * Not thread safe by design: leases and releases happen on the event loop of the connection.
 */
public class DeflaterPool {
    private static final int DEFAULT_MAX_IDLE_PER_THREAD = 16;

    public static final DeflaterPool DEFAULT = new DeflaterPool(5, DEFAULT_MAX_IDLE_PER_THREAD);

    private final int compressionLevel;
    private final int maxIdlePerThread;
    private final FastThreadLocal<ArrayDeque<Deflater>> idle = new FastThreadLocal<>() {
        @Override
        protected ArrayDeque<Deflater> initialValue() {
            return new ArrayDeque<>();
        }

        @Override
        protected void onRemoval(ArrayDeque<Deflater> deflaters) {
            deflaters.forEach(Deflater::end);
            deflaters.clear();
        }
    };

    public DeflaterPool(int compressionLevel, int maxIdlePerThread) {
        this.compressionLevel = compressionLevel;
        this.maxIdlePerThread = maxIdlePerThread;
    }

    Deflater lease() {
        Deflater deflater = idle.get().poll();
        if (deflater != null) {
            return deflater;
        }
        return new Deflater(compressionLevel, true);
    }

    /**
     * The compressor starts the next lease with an empty dictionary: nothing written for one response, or for one
     * connection, can be referenced by the next one.
     */
    void release(Deflater deflater) {
        ArrayDeque<Deflater> deflaters = idle.get();
        if (deflaters.size() < maxIdlePerThread) {
            deflater.reset();
            deflaters.push(deflater);
        } else {
            deflater.end();
        }
    }

    @VisibleForTesting
    int idleCount() {
        return idle.get().size();
    }
}
