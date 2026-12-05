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

package org.apache.james.smtpserver;

import java.util.Optional;

import jakarta.mail.MessagingException;

import org.apache.commons.configuration2.Configuration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.james.protocols.smtp.SMTPRetCode;
import org.apache.james.protocols.smtp.SMTPSession;
import org.apache.james.protocols.smtp.dsn.DSNStatus;
import org.apache.james.protocols.smtp.hook.HookResult;
import org.apache.james.protocols.smtp.hook.HookReturnCode;
import org.apache.mailet.Mail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Refuses a message carrying at least a given number of Received headers (RFC 5321 section 6.3): it is likely looping.
 *
 * The Received header added by this server is counted. This is the SMTP counterpart of the RelayLimit matcher, which
 * matches on the same condition.
 *
 * Example XML configuration:
 * <pre>{@code
 * <handler class="org.apache.james.smtpserver.RelayLimitMessageHook">
 *     <limit>30</limit>
 * </handler>
 * }</pre>
 */
public class RelayLimitMessageHook implements JamesMessageHook {
    private static final Logger LOGGER = LoggerFactory.getLogger(RelayLimitMessageHook.class);
    private static final String RECEIVED = "Received";
    static final int DEFAULT_LIMIT = 30;

    private int limit = DEFAULT_LIMIT;

    @Override
    public void init(Configuration config) throws ConfigurationException {
        int configuredLimit = config.getInt("limit", DEFAULT_LIMIT);
        if (configuredLimit <= 0) {
            throw new ConfigurationException("'limit' needs to be strictly positive");
        }
        this.limit = configuredLimit;
    }

    @Override
    public HookResult onMessage(SMTPSession session, Mail mail) {
        try {
            int received = Optional.ofNullable(mail.getMessage().getHeader(RECEIVED))
                .map(values -> values.length)
                .orElse(0);
            if (received >= limit) {
                LOGGER.warn("Refusing {}: {} Received headers reach the limit of {}", mail.getName(), received, limit);
                return HookResult.builder()
                    .hookReturnCode(HookReturnCode.deny())
                    .smtpReturnCode(SMTPRetCode.TRANSACTION_FAILED)
                    .smtpDescription(DSNStatus.getStatus(DSNStatus.PERMANENT, DSNStatus.NETWORK_LOOP) + " Too many Received headers: mail loop detected")
                    .build();
            }
            return HookResult.DECLINED;
        } catch (MessagingException e) {
            LOGGER.warn("Could not count the Received headers of {}", mail.getName(), e);
            return HookResult.DENYSOFT;
        }
    }
}
