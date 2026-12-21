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

package org.apache.james.smtpserver.fastfail;

import org.apache.commons.configuration2.Configuration;
import org.apache.commons.configuration2.ex.ConfigurationException;
import org.apache.james.protocols.api.handler.ProtocolHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MaxRcptHandler extends org.apache.james.protocols.smtp.core.fastfail.MaxRcptHandler implements ProtocolHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(MaxRcptHandler.class);

    public static final int DEFAULT_MAX_RCPT = 1000;
    // RFC 5321 section 4.5.3.1.8
    public static final int MINIMUM_MAX_RCPT = 100;

    @Override
    public void init(Configuration config) throws ConfigurationException {
        int maxRcpt = config.getInt("maxRcpt", DEFAULT_MAX_RCPT);
        if (maxRcpt < 0) {
            throw new ConfigurationException("'maxRcpt' must be positive, or " + UNLIMITED + " for no limit");
        }
        if (maxRcpt != UNLIMITED && maxRcpt < MINIMUM_MAX_RCPT) {
            // Not refused, as such configurations used to be accepted
            LOGGER.warn("'maxRcpt' is {} while RFC 5321 section 4.5.3.1.8 asks SMTP servers to accept at least {} recipients per mail: "
                + "clients may fail to send to more recipients", maxRcpt, MINIMUM_MAX_RCPT);
        }
        setMaxRcpt(maxRcpt);
    }
}
