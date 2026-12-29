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


import java.util.Objects;
import java.util.Optional;

import org.apache.james.util.Host;
import org.apache.james.util.Size;

import com.google.common.base.MoreObjects;
import com.google.common.base.Preconditions;

public class SpamAssassinConfiguration {

    private final Host host;
    private final Optional<Size> maxPartSize;

    public SpamAssassinConfiguration(Host host) {
        this(host, Optional.empty());
    }

    public SpamAssassinConfiguration(Host host, Optional<Size> maxPartSize) {
        Preconditions.checkArgument(maxPartSize.map(Size::asBytes).orElse(1L) > 0, "The maximum part size needs to be strictly positive");
        this.host = host;
        this.maxPartSize = maxPartSize;
    }

    public Host getHost() {
        return host;
    }

    /**
     * Only the beginning of larger parts of a message is submitted to SpamAssassin
     */
    public Optional<Size> getMaxPartSize() {
        return maxPartSize;
    }

    @Override
    public final boolean equals(Object o) {
        if (o instanceof SpamAssassinConfiguration) {
            SpamAssassinConfiguration that = (SpamAssassinConfiguration) o;

            return Objects.equals(this.host, that.host)
                && Objects.equals(this.maxPartSize, that.maxPartSize);
        }
        return false;
    }

    @Override
    public final int hashCode() {
        return Objects.hash(host, maxPartSize);
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
            .add("host", host)
            .add("maxPartSize", maxPartSize)
            .toString();
    }
}