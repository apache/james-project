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

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.apache.james.imap.api.process.ImapSession;
import org.apache.james.imap.api.process.SelectedMailbox;
import org.apache.james.metrics.api.Metric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Compacts the selected mailbox once the client sent nothing for a while, see
 * {@link SelectedMailbox#compactUponInactivity(SelectedMailbox.CompactionSettings)}.
 *
 * <p>Checked at each period of {@code delay} without input from the client, so that a selected mailbox that could not
 * be compacted yet, such as one too small or busy at the previous period, can be at a later one. Whether a selected
 * mailbox compacts again once something used what it compacted is its own choice: {@code SelectedMailboxImpl} compresses
 * its UID to MSN mapping once per selection, a session that needed its old messages back being likely to need them
 * again. Compaction is CPU bound and runs off the event loop. It is skipped while a request other than IDLE is
 * executing. Each compaction is counted by {@code compactionsMetric}.</p>
 */
public class CompactUponInactivityHandler extends IdleStateHandler implements NettyConstants {
    private static final Logger LOGGER = LoggerFactory.getLogger(CompactUponInactivityHandler.class);

    private final SelectedMailbox.CompactionSettings settings;
    private final Metric compactionsMetric;

    public CompactUponInactivityHandler(Duration delay, SelectedMailbox.CompactionSettings settings, Metric compactionsMetric) {
        super(delay.toMillis(), 0, 0, TimeUnit.MILLISECONDS);
        this.settings = settings;
        this.compactionsMetric = compactionsMetric;
    }

    @Override
    protected void channelIdle(ChannelHandlerContext ctx, IdleStateEvent e) {
        if (e.state() != IdleState.READER_IDLE) {
            return;
        }
        Optional<SelectedMailbox> selected = Optional.ofNullable(ctx.channel().attr(IMAP_SESSION_ATTRIBUTE_KEY).get())
            .map(ImapSession::getSelected);
        if (selected.isEmpty() || !selected.get().canCompactUponInactivity(settings)) {
            return;
        }
        if (isBusy(ctx.channel(), selected.get())) {
            return;
        }
        Mono.fromRunnable(() -> {
            // A request may have started since the event loop checked: compressing would then likely be undone
            if (!isBusy(ctx.channel(), selected.get()) && selected.get().compactUponInactivity(settings)) {
                compactionsMetric.increment();
            }
        })
            .subscribeOn(Schedulers.parallel())
            .subscribe(any -> {

            }, error -> LOGGER.warn("Failed compacting the selected mailbox upon inactivity", error));
    }

    private static boolean isBusy(Channel channel, SelectedMailbox selected) {
        return ImapChannelUpstreamHandler.isExecutingRequest(channel) && !selected.isIdling();
    }
}
